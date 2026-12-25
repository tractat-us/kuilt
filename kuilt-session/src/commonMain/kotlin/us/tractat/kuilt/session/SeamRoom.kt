@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.session

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.flushWithin
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.core.validFirstHop
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.Delegation
import us.tractat.kuilt.identity.DelegationJudgement
import us.tractat.kuilt.identity.DelegationTrust
import us.tractat.kuilt.identity.DelegationVerdict
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantBasis
import us.tractat.kuilt.identity.GrantHost
import us.tractat.kuilt.identity.GrantPresenter
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.GrantTrust
import us.tractat.kuilt.identity.GrantVerdict
import us.tractat.kuilt.identity.HearOutcome
import us.tractat.kuilt.identity.HostRosterEntry
import us.tractat.kuilt.identity.HostWelcome
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaGraph
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionRequest
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.DepartedMembers
import us.tractat.kuilt.session.admit.GrantIssuer
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.KeyAdmission
import us.tractat.kuilt.session.admit.KeyedHello
import us.tractat.kuilt.session.admit.PendingChallenges
import us.tractat.kuilt.session.admit.keyed
import us.tractat.kuilt.session.admit.ProtocolVersion
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.admit.ReturnKind
import us.tractat.kuilt.session.admit.Seat
import us.tractat.kuilt.session.admit.SeatDecision
import us.tractat.kuilt.session.admit.SeatLiveness
import us.tractat.kuilt.session.admit.SupersededIds
import us.tractat.kuilt.session.admit.decideSeat
import us.tractat.kuilt.session.admit.newcomerRequest
import us.tractat.kuilt.session.admit.stillGood
import us.tractat.kuilt.session.election.ElectionLobby
import us.tractat.kuilt.session.election.LobbyMessage
import us.tractat.kuilt.session.election.SeamElectionLobby
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.session.partition.DefaultJoinerReconnectController
import us.tractat.kuilt.session.partition.JoinerOutcome
import us.tractat.kuilt.session.partition.JoinerReconnectController
import us.tractat.kuilt.session.partition.JoinerReconnectEvent
import us.tractat.kuilt.session.partition.JoinerResumeHost
import us.tractat.kuilt.session.partition.JoinerResumeMachine
import us.tractat.kuilt.session.partition.ProvenResume
import us.tractat.kuilt.session.partition.ResumeRefusal
import us.tractat.kuilt.session.partition.ResumeResult
import us.tractat.kuilt.session.partition.RoomId
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.session.SeamRoom")

/**
 * The process-wide room counter behind [SeamRoomFactory.mintRoomId] — see its KDoc for why the mint
 * needs one at all, and why it is not per-factory.
 *
 * Atomic because rooms are woven from arbitrary coroutines on arbitrary dispatchers; a plain `var`
 * would lose increments and hand two rooms one id, which is the very bug the counter exists to fix.
 */
private val roomSequence = atomic(0L)

/**
 * Factory for a **host-side** [JoinerReconnectController], invoked once when a host room starts
 * with the room-owned [roomId], [scope], and clock — the three inputs a controller needs but that
 * only exist after the seam is woven (the `roomId` is minted against the host's woven `selfId`), so
 * a caller cannot pre-build the instance and must supply this lambda instead.
 *
 * Supply it to [SeamRoomFactory] to replace the default fixed-window hold with a custom policy —
 * for example a **predicate or unbounded hold** that keeps a disconnected joiner's seat open for as
 * long as a durable rejoin record exists, driving [JoinerReconnectController.expire] itself when
 * that record is gone rather than on a fixed timer. When no factory is supplied the room builds the
 * default [DefaultJoinerReconnectController], whose window is [HeartbeatConfig.reconnectWindow].
 */
public typealias JoinerReconnectControllerFactory =
    (roomId: RoomId, scope: CoroutineScope, clock: () -> Instant) -> JoinerReconnectController

/**
 * [Loom]-backed implementation of [RoomFactory]: the factory for a device that **joins** rooms, and
 * may host them too.
 *
 * Each call to [host] or [join] weaves a [Seam] via [loom] (new on most looms; one holding a live
 * session may answer a repeat with it), wraps it in a [SeamRoom], and drives the admit/identify
 * handshake:
 * - **Host** side: passively collects [AdmitMessage.Hello] from new peers and
 *   replies with [AdmitMessage.Welcome], adding the peer to the roster and
 *   broadcasting the welcome to all other admitted members.
 * - **Joiner** side: immediately sends [AdmitMessage.Hello] via broadcast and
 *   waits for the [AdmitMessage.Welcome] that confirms admission.
 *
 * A device that only ever hosts — a server, a relay — builds a [SeamHostRoomFactory] instead, which
 * takes no device id and cannot join.
 *
 * [scope] is used to launch the per-Room admit loop coroutines. Callers should
 * use a scope whose lifetime matches the room's intended lifetime (e.g.
 * `backgroundScope` in tests, a structured session scope in production).
 *
 * [SeamRoom]'s internal membership state is guarded by a reentrant lock and is
 * safe under any dispatcher, including multi-threaded ones such as
 * `Dispatchers.Default`. Suspend calls (sends, broadcasts) are always performed
 * outside the lock.
 *
 * [clock] is required (not defaulted) so callers must make an explicit choice:
 * use [SeamRoomFactory.systemClock] for production wall-clock time or supply
 * a virtual clock in tests. An accidental epoch-zero default would ship wrong
 * timestamps silently.
 *
 * [deviceKeyStore] holds this device's key, and is required for the same reason: whether a device
 * is remembered across restarts is the caller's choice, not a default. Pass a platform store to be
 * recognised when the app comes back, or `InMemoryDeviceKeyStore()` to be a new device every run
 * (tests, and apps that choose not to be remembered). Every room this factory makes shares it, since
 * they are all the same device. Its key travels in every `Hello` and on every [Member]. A host
 * admits a joiner only once the joiner has signed a proof under that key, so on a host every
 * member's key is verified; on a joiner the host's own entry is verified (the host signed, under
 * that key, the exchange whose `Welcome` admitted the joiner) and every other member's key is
 * host-asserted (#3211, #4429; see [Member]).
 * [host], [join] and [adopt] each read the key from it once, before the room exists, and throw to
 * their caller when the store cannot produce one; a room never reads the store for its key (see
 * [RoomDevice]).
 *
 * [actAs] says who every room this factory makes speaks as: this device itself, or one of its
 * personas (see [ActAs]). It is required, never defaulted, so the app makes that choice; a device
 * with no personas passes `{ ActAs.Device }`. [host], [join], [adopt] and [electLobby] each call it
 * **once**, and the room keeps the answer for its lifetime, resumes and readmits included, so a
 * persona switch while a room runs never readmits its seat as someone else. [electLobby] reads it
 * before the election decides this device's role, so hosting and joining speak as the same one.
 *
 * [deviceId] is the app's own id for this device, and it is required beside the key store for the
 * same reason the key store is: every join from this factory speaks for this one device, so a join
 * cannot leave it out (#3868). It is a provider rather than a value so that an app whose device id
 * changes — an account wipe that mints a new one — sends the current id: [join], a joiner [adopt]
 * and [ElectionLobby.awaitRoom] each call it **once**, at the start of the call, and read this
 * device's key from [deviceKeyStore] at the same moment, so a room always pairs an id with the key
 * that was current beside it. The room keeps both for its lifetime, resumes included. A host sends
 * no `Hello`, so [host], a host [adopt] and [ElectionLobby.start] never call it. The joiner sends the id in its
 * `Hello` and signs it into its proof, and the host records it as the member's
 * [MemberIdentity.deviceId].
 *
 * A room acting as a persona sends that persona's own id instead,
 * [us.tractat.kuilt.identity.StoredPersona.localDeviceId], and never calls [deviceId]: one id under
 * two personas would link them at every host (personas Decided 16). A room acting as an ephemeral
 * persona sends no id at all. So an app whose rooms all act as personas still passes a provider, which
 * only an [ActAs.Device] room reads.
 *
 * A host signs its room id into every challenge, and a joiner signs its device id into every proof,
 * so [host], [join] and [adopt] throw [IllegalArgumentException] for a `roomId` or device id no
 * statement could carry — one holding an unpaired surrogate, or whose UTF-8 is longer than 65 535
 * bytes — before they touch the loom or the seam. Left to the exchange, it would fail every
 * attempt. An empty device id is refused the same way: the proof signs an empty id exactly as it
 * signs none, so it would bring back the join with no device id that a required provider exists to
 * rule out. [ElectionLobby.awaitRoom] refuses either before its election runs, though by then
 * [electLobby] has already woven the lobby's seam.
 *
 * [instance] names this process among the processes that share [deviceKeyStore], such as one browser
 * tab among several on one origin (#4256). Those processes hold one key, so acting as one persona they
 * would derive one peer id in a room, and each would take the other's seat. The instance enters the id
 * a room acting as a persona derives ([derivedPeerId]) in every room this factory hosts, joins or
 * lobbies, so each process is its own member. Pass a name that is the same when the process comes
 * back and different in each process: a web app passes a tab id it keeps in `sessionStorage`, which
 * survives a reload and differs per tab. A random name per run would cost a reloaded tab its seat.
 * `null`, the default, names none, and every room derives the id it derived before instances existed,
 * byte for byte. Acting as the device it changes nothing: the room presents its loom's own id, which
 * is already one per seam. An empty name, or one that is not well-formed text, throws
 * [IllegalArgumentException] here.
 *
 * [heartbeatConfig] controls partition-detection timing.
 *
 * [admitTimeout] bounds the joiner's admit handshake: if no
 * [AdmitMessage.Welcome] arrives within this window after the joiner's `Hello`,
 * the room surfaces a terminal [MembershipEvent.AdmissionFailed] with
 * [AdmissionFailure.TimedOut] instead of waiting forever (#1178). A host uses it too, as how long
 * a challenge it sent stays open for the joiner's proof (#3211).
 *
 * To host and join rooms on channels of a seam the device has already woven, such as a table's room
 * beside a lobby, build the factory over [us.tractat.kuilt.core.NamedMux.loom].
 *
 * @sample us.tractat.kuilt.session.sampleTabInstance
 * @see SeamRoomFactory.systemClock for the production convenience constructor.
 */
public class SeamRoomFactory(
    private val loom: Loom,
    private val scope: CoroutineScope,
    private val clock: () -> Instant,
    deviceKeyStore: DeviceKeyStore,
    private val actAs: suspend () -> ActAs,
    private val deviceId: () -> String,
    heartbeatConfig: HeartbeatConfig = HeartbeatConfig(),
    admitTimeout: Duration = DEFAULT_ADMIT_TIMEOUT,
    /**
     * How many unread frames each room this factory builds holds per member for [Room.incomingFrom]
     * (#2802). Default [DEFAULT_MEMBER_INBOX_CAPACITY].
     *
     * **`0` holds nothing**, and is how a consumer that never reads [Room.incomingFrom] opts out of
     * paying for it. That cost is real on the *joiner* side: a room opens an inbox for every member it
     * admits, and a joiner admits the host — and, on a mesh, every other member it is told about — so a
     * client that only ever reads [Room.incoming] would otherwise hold that many of the host's frames
     * per member until the depth is exceeded. Attach snapshots are exactly the large frames this holds.
     *
     * With `0`, [Room.incomingFrom] throws [IllegalStateException] rather than handing back an
     * immediately-completing flow: a consumer that disabled holding and then reads per-member frames has
     * a configuration error, and completion is a signal ("this admission ended") that such a consumer
     * would act on in a loop.
     */
    memberInboxCapacity: Int = DEFAULT_MEMBER_INBOX_CAPACITY,
    /**
     * Optional override for the **host-side** reconnect-window controller (#1614). When supplied,
     * every host room this factory creates drives the [JoinerReconnectController] this lambda builds
     * instead of the default fixed-window [DefaultJoinerReconnectController] — letting a host
     * application implement its own hold policy, e.g. a predicate/unbounded hold that keeps a
     * disconnected joiner's seat open while a durable rejoin record exists and drives
     * [JoinerReconnectController.expire] itself. Ignored for joiner rooms. See
     * [JoinerReconnectControllerFactory].
     */
    reconnectControllerFactory: JoinerReconnectControllerFactory? = null,
    /**
     * This process's name among the processes that share [deviceKeyStore], such as one browser tab
     * among several on one origin (#4256). `null`, the default, names none. See the class KDoc.
     */
    @IntroducedAt("0.7.9") private val instance: String? = null,
    /**
     * Where every room this factory makes draws its nonces, membership ids and pass ids.
     * [RoomEntropy.Secure], the default, is the only source an app can pass; a seeded one is for
     * kuilt's own rigs.
     */
    @IntroducedAt("0.7.9") entropy: RoomEntropy = RoomEntropy.Secure,
) : RoomFactory {
    init {
        instance?.let(PeerIdDerivation::requireInstance)
    }

    private val rooms = SeamRooms(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = deviceKeyStore,
        actAs = actAs,
        heartbeatConfig = heartbeatConfig,
        admitTimeout = admitTimeout,
        memberInboxCapacity = memberInboxCapacity,
        reconnectControllerFactory = reconnectControllerFactory,
        instance = instance,
        entropy = entropy,
    )

    override suspend fun host(pattern: Pattern, memberName: String?, roomId: RoomId?, admission: HostAdmission): Room =
        rooms.host(pattern, memberName, roomId, admission)

    /**
     * Join an existing room as a [SessionRole.Joiner], sending the id [deviceId] gives now, with the
     * key [deviceKeyStore] holds now. A room acting as a persona sends the persona's
     * [us.tractat.kuilt.identity.StoredPersona.localDeviceId] with the persona's key, and never calls
     * [deviceId].
     *
     * @throws IllegalArgumentException when that id is empty or cannot be signed into a proof (see
     *   [SeamRoomFactory]), before the loom is touched.
     */
    override suspend fun join(tag: Tag, memberName: String?): Room = join(tag, memberName, peerId = null)

    /**
     * As [join], presenting [peerId] in the room when it is given, and otherwise the id
     * [derivedPeerId] gives for [tag], this factory's loom, its instance and the [ActAs] this join reads: a
     * persona's or an ephemeral persona's own id for this room, keyed under its key when the loom
     * says its ids are keyed, or, acting as the device, the loom's own.
     *
     * An explicit id always wins, whoever the room acts as. It is how a caller presents an id the
     * derivation does not make, such as a keyed id under a label of its own. The id reaches the loom
     * as [Rendezvous.selfId], on this weave and on every re-weave a resume makes.
     *
     * @throws IllegalArgumentException as [join], before the loom is touched, and when no [peerId] is
     *   given and [tag]'s names are too long to derive over (see [derivedPeerId]).
     */
    public suspend fun join(tag: Tag, memberName: String?, peerId: PeerId?): Room {
        val acting = actAs()
        val chosen = peerId ?: PeerIdDerivation.of(acting, tag, loom, instance)
        return rooms.join(tag, memberName, joiningDevice(acting), chosen)
    }

    /**
     * Adopt an **already-woven** [seam] into a [Room] with an explicit [role] — no re-weave.
     *
     * Unlike [host]/[join] (which each weave through the loom), [adopt] takes ownership of a seam the
     * caller wove, so the calling layer can weave the mesh once and decide role afterward (the
     * host-election lobby, #1439). The returned [Room] owns the seam's lifetime from here:
     * [Room.leave] closes it — correct, because the seam is handed over exactly once.
     *
     * [role] is fixed for the room's lifetime. A host's role carries what only a host needs: the
     * [AdoptRole.Host.admission] it decides newcomers with, and the room's identity
     * ([AdoptRole.Host.roomId]) when the caller supplies one. A joiner learns the room's id from the
     * host's `Welcome`, and decides nothing, so [AdoptRole.Joiner] carries neither. [roomKey] is the
     * admit-gate key ([us.tractat.kuilt.core.Pattern.roomKey]); [memberName] is this peer's own roster
     * label (null → peer-id-derived).
     *
     * [reweave] threads resume-after-tear into the adopted room (#1618). When null (the default) a
     * joiner whose host link tears goes terminal ([MembershipEvent.HostLost]) — the pre-#1618
     * behaviour, correct for a seam that cannot heal. When the adopted seam **self-heals in place**
     * (a fabric that re-forms `Woven → Weaving → Woven` on peer loss rather than latching
     * [us.tractat.kuilt.core.SeamState.Torn] — e.g. a redialing radio loom), pass `reweave = { seam }`
     * so a transient blip runs the [JoinerResumeMachine] reconnect (wait for `Woven`, say Hello
     * again) instead of going straight to terminal. See the [SeamRoom] `reweave` KDoc for the
     * same-instance-heal contract this must satisfy.
     *
     * A host's room id does **not** make a host restart resumable — see [Room.roomId]: a restarted
     * host holds no seats.
     *
     * A joiner sends the id [join] sends: the one [deviceId] gives now, or a persona's own. A host
     * sends no `Hello`, so a host adopt does not call [deviceId].
     *
     * @throws IllegalArgumentException when a host's room id, or a joiner's device id, cannot be signed
     *   into the key-proving exchange: it holds an unpaired surrogate, or its UTF-8 is longer than
     *   65 535 bytes; or when a joiner's device id is empty. Checked before the seam is touched.
     */
    public suspend fun adopt(
        seam: Seam,
        role: AdoptRole,
        memberName: String? = null,
        roomKey: String? = null,
        reweave: (suspend () -> Seam)? = null,
    ): Room {
        val reader = SeamReader(seam, scope)
        val healed = reweave?.let { weave -> suspend { reader.seam.viewOf(weave()) } }
        return when (role) {
            is AdoptRole.Host -> rooms.adoptHost(reader, role, memberName, roomKey, healed, rooms.hostingDevice(role, actAs()))
            AdoptRole.Joiner -> rooms.adoptJoiner(reader, memberName, roomKey, healed, joiningDevice(actAs()))
        }
    }

    /**
     * Symmetric lobby entry both peers call identically: weave the mesh via
     * [us.tractat.kuilt.core.Rendezvous.New] (a constant session name), then return an
     * [ElectionLobby] over the woven seam. Every peer elects the same host: the highest [priority],
     * and among peers tied at it the lowest peer id (`electHost(peers, priorities)`). On Start the
     * elected host runs the freeze round and each peer adopts a [Room] once (#1439).
     *
     * **[priority] is required, and 0 is the neutral value.** Pass 0 everywhere and the election is
     * the lowest peer id, as it was before the priority existed. Pass more on the peer that should
     * host, such as a tablet in the middle of the table or a device on mains power: a peer id derived
     * from a key cannot be chosen, so this is the way to bias the election. The lobby tells every peer
     * its priority ([ElectionLobby.priorities]); a peer that has not told this one yet, or runs a build
     * from before the priority (`ProtocolVersion` 9), counts as 0.
     *
     * **A nonzero priority in a room with a v9 peer elects nobody until that peer leaves.** The v9
     * peer elects by id alone and acknowledges only the host it elects, so no host can commit: the
     * room never splits, but [ElectionLobby.start] keeps retrying. Nothing tells an app before
     * admission that a peer runs v9. Every caller in this repository passes 0, which elects the same
     * host under both rules.
     *
     * @param priority this peer's election priority, never negative, since a silent peer counts as 0.
     * @throws IllegalArgumentException if [priority] is negative, before anything is woven.
     * @sample us.tractat.kuilt.session.election.electLobbyWithPrioritySample
     *
     * The seam's lifetime belongs to the lobby until a [Room] adopts it (or [ElectionLobby.leave]).
     *
     * A peer does not know its role until the election settles, which is why the lobby lives on the
     * factory that can join: a member's [ElectionLobby.awaitRoom] sends the id [join] sends.
     *
     * **Weave timeout:** this delegates to the [Loom]'s own `weave`. On a real radio fabric (e.g.
     * `NwLoom`) `weave` blocks until the first peer resolves and may time out if no peer appears —
     * configure the fabric's weave timeout generously for a "wait for players" lobby. The lobby's
     * live membership always reads from [ElectionLobby.peers] (the woven seam), never a discovery roster.
     */
    public suspend fun electLobby(pattern: Pattern, priority: Int): ElectionLobby {
        require(priority >= 0) { "electLobby: an election priority is never negative, got $priority" }
        val acting = actAs()
        // Woven as the id this device presents whichever role the election gives it, refusing a
        // joiner too old to read that id (a device-acting peer chooses none and weaves as before).
        val seam = loom.weave(Rendezvous.New(pattern, PeerIdDerivation.of(acting, pattern, loom, instance)?.let(OldJoinerRefusal::hostAs)))
        return SeamElectionLobby(
            reader = SeamReader(seam, scope),
            factory = this,
            scope = scope,
            clock = clock,
            roomKey = pattern.roomKey,
            actAs = acting,
            priority = priority,
        )
    }

    /**
     * Reads the id a room acting as [actAs] sends, refuses an id no proof could carry, and then reads
     * the key for [actAs], for a joining entry point to call before it builds anything.
     *
     * The id follows [actAs] (personas Decided 16): [ActAs.Device] reads [deviceId] once,
     * [ActAs.Persona] sends the persona's [us.tractat.kuilt.identity.StoredPersona.localDeviceId] and
     * never calls [deviceId], so two personas on one device send two ids, and [ActAs.Ephemeral] sends
     * none and never calls [deviceId] either (personas Task 8.1). Empty is refused as well as
     * unsignable: the proof signs `""` exactly as it signs no id, and a host would record none.
     *
     * The id and the key are read together so that a wipe — [DeviceKeyStore.forget] and a new id —
     * landing while a lobby member waits cannot pair the old id with the new key: the room it adopts
     * holds the pair read here.
     */
    internal suspend fun joiningDevice(actAs: ActAs): JoiningDevice {
        val id = when (actAs) {
            ActAs.Device -> deviceId().also { id ->
                require(id.isNotEmpty()) {
                    "deviceId: the provider returned an empty id, which a proof signs the same as no id at all; " +
                        "a factory that joins must name its device"
                }
                KeyAdmission.requireSignable(deviceId = id)
            }
            // 32 lowercase hex characters, made by the persona store: never empty, always signable.
            is ActAs.Persona -> actAs.persona.localDeviceId
            // An ephemeral persona names no device, so its Hello and proof carry none.
            is ActAs.Ephemeral -> null
        }
        return JoiningDevice(id, rooms.device(actAs))
    }

    /**
     * The device a host speaks as, read and checked against [role] before [adoptHost], because a key
     * store can be slow or fail. [actAs] is what the election lobby read once, when it was made, so its
     * host and its joiners speak as one.
     *
     * @throws IllegalArgumentException when [role]'s room id cannot be signed, checked before the key is
     *   read, or its admission's persona cache checks another key scheme.
     */
    internal suspend fun hostingDevice(role: AdoptRole.Host, actAs: ActAs): RoomDevice = rooms.hostingDevice(role, actAs)

    /** Adopts the seam [reader] reads as the host, speaking as [device], which the caller read through [hostingDevice]. */
    internal suspend fun adoptHost(
        reader: SeamReader,
        role: AdoptRole.Host,
        memberName: String?,
        roomKey: String?,
        reweave: (suspend () -> SendOnlySeam)?,
        device: RoomDevice,
    ): Room = rooms.adoptHost(reader, role, memberName, roomKey, reweave, device)

    /**
     * Adopts the seam [reader] reads as a joiner that [joining] names, which the caller already read through
     * [joiningDevice] — the lobby reads it when [ElectionLobby.awaitRoom] is called, before the
     * election runs, and adopts with that same pair.
     */
    internal suspend fun adoptJoiner(
        reader: SeamReader,
        memberName: String?,
        roomKey: String?,
        reweave: (suspend () -> SendOnlySeam)?,
        joining: JoiningDevice,
    ): Room = rooms.adoptJoiner(reader, memberName, roomKey, reweave, joining)

    public companion object {
        /**
         * The peer id a room joined through [tag] over [loom] presents while acting as [actAs], when
         * no explicit id is passed to [join]: known before the join, and before any factory exists,
         * so a caller can configure with it. Pass the loom the factory will be built with.
         *
         * A persona, or an ephemeral persona, derives its own id from its key on this device and from
         * [tag]: the same on every run, different in every room, and different for every persona. It
         * starts `kp-`. Over a hub link declared per hub
         * ([us.tractat.kuilt.core.TransportCapability.derivedIdScope]), a stored persona's is one id
         * for every room on that hub instead, and [tag] does not enter it. [ActAs.Device] derives
         * nothing, and this returns `null`: the room presents the id the app gave its loom, as
         * [Rendezvous.selfId] means `null`.
         *
         * When [loom] says its ids are keyed ([us.tractat.kuilt.core.TransportCapability.keyedPeerIds]),
         * as a hub link the app declared keyed does, the id is that `kp-` id as a label under the
         * persona's key: `<did:key>/kp-…`. A keyed hub admits only an id under the key the link
         * proved, and a dial as the persona proves this key. One persona's rooms then share the key
         * and differ in the label, so on a mesh hub, where every spoke sees every other spoke's id,
         * anyone on that hub can tell the persona's rooms there are one persona's.
         *
         * Only the fields [Tag] declares are read: its session name, its peer key and its room key.
         * Two tags that agree on those give one id, whatever else differs between them.
         *
         * [instance] is the factory's own (see [SeamRoomFactory]): pass the one the factory is built
         * with. Each instance gives its own id in the room, and `null`, the default, gives the id
         * derived before instances existed. Acting as the device it changes nothing.
         *
         * @throws IllegalArgumentException when those names, each in UTF-8 behind a two-byte length,
         *   come to more than 65 535 bytes together, which one name that long does alone; or when
         *   [instance] is empty or not well-formed text.
         * @sample us.tractat.kuilt.session.sampleDerivedPeerId
         */
        public fun derivedPeerId(
            actAs: ActAs,
            tag: Tag,
            loom: Loom,
            @IntroducedAt("0.7.9") instance: String? = null,
        ): PeerId? = PeerIdDerivation.of(actAs, tag, loom, instance)

        /**
         * The peer id a room hosted with [pattern] over [loom], or an election lobby woven with it,
         * presents while acting as [actAs]: as the [Tag] form, over the pattern's session name and
         * room key, keyed as it is, and [instance] as there. [Pattern.maxPeers] does not enter it.
         * Except over a hub link declared per hub, where a stored persona's id names the hub and not
         * the pattern, as in the [Tag] form.
         *
         * @throws IllegalArgumentException as the [Tag] form, over those two names.
         */
        public fun derivedPeerId(
            actAs: ActAs,
            pattern: Pattern,
            loom: Loom,
            @IntroducedAt("0.7.9") instance: String? = null,
        ): PeerId? = PeerIdDerivation.of(actAs, pattern, loom, instance)

        /**
         * Production convenience constructor that wires [kotlin.time.Clock.System.now()]
         * as the clock. Use this for real deployments where wall-clock timestamps are needed.
         *
         * Tests should construct [SeamRoomFactory] directly with a virtual clock so
         * timestamps are deterministic and test-controlled.
         */
        public fun systemClock(
            loom: Loom,
            scope: CoroutineScope,
            deviceKeyStore: DeviceKeyStore,
            actAs: suspend () -> ActAs,
            deviceId: () -> String,
            heartbeatConfig: HeartbeatConfig = HeartbeatConfig(),
            admitTimeout: Duration = DEFAULT_ADMIT_TIMEOUT,
            memberInboxCapacity: Int = DEFAULT_MEMBER_INBOX_CAPACITY,
            reconnectControllerFactory: JoinerReconnectControllerFactory? = null,
            @IntroducedAt("0.7.9") instance: String? = null,
        ): SeamRoomFactory = SeamRoomFactory(
            loom = loom,
            scope = scope,
            clock = { Clock.System.now() },
            deviceKeyStore = deviceKeyStore,
            actAs = actAs,
            deviceId = deviceId,
            heartbeatConfig = heartbeatConfig,
            admitTimeout = admitTimeout,
            memberInboxCapacity = memberInboxCapacity,
            reconnectControllerFactory = reconnectControllerFactory,
            instance = instance,
        )

        /**
         * Default joiner admit deadline (#1178). Generous enough to cover a relay round-trip and
         * host-side admit work on a slow link, short enough that a dropped/refused `Hello` fails
         * loudly in seconds rather than hanging. Override per deployment via the [admitTimeout]
         * constructor parameter.
         */
        internal val DEFAULT_ADMIT_TIMEOUT: Duration = 30.seconds

        /**
         * Default per-member inbox depth (#2802) — how many unread frames a room this factory builds
         * holds for each member's [Room.incomingFrom]. Override per deployment via the
         * [memberInboxCapacity] constructor parameter, which `0` turns off entirely.
         *
         * Deliberately not a public constant: the depth a room was built with is a property of that
         * room, not a number a consumer should read off the factory type and reason about.
         */
        internal val DEFAULT_MEMBER_INBOX_CAPACITY: Int = 64
    }
}

/**
 * [Loom]-backed [HostRoomFactory]: the factory for a device that only ever **hosts** — a server, a
 * relay, the accept loop of a [RoomHost]. It takes no device id, because a host sends no `Hello`, and
 * it has no way to join: a device that joins builds a [SeamRoomFactory], whose device-id provider is
 * required (#3868). Its parameters mean what [SeamRoomFactory]'s do, and its [host] behaves the same:
 * it reads [actAs] once per room, and the room speaks as that one for its lifetime.
 *
 * @see SeamHostRoomFactory.systemClock for the production convenience constructor.
 */
public class SeamHostRoomFactory(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    deviceKeyStore: DeviceKeyStore,
    actAs: suspend () -> ActAs,
    heartbeatConfig: HeartbeatConfig = HeartbeatConfig(),
    admitTimeout: Duration = SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT,
    /** As [SeamRoomFactory]'s `memberInboxCapacity`. */
    memberInboxCapacity: Int = SeamRoomFactory.DEFAULT_MEMBER_INBOX_CAPACITY,
    /** As [SeamRoomFactory]'s `reconnectControllerFactory`: every room this factory makes is a host. */
    reconnectControllerFactory: JoinerReconnectControllerFactory? = null,
) : HostRoomFactory {
    private val rooms = SeamRooms(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = deviceKeyStore,
        actAs = actAs,
        heartbeatConfig = heartbeatConfig,
        admitTimeout = admitTimeout,
        memberInboxCapacity = memberInboxCapacity,
        reconnectControllerFactory = reconnectControllerFactory,
        // A host-only factory takes no instance: its rooms present the ids derived before instances existed.
        instance = null,
        entropy = RoomEntropy.Secure,
    )

    override suspend fun host(pattern: Pattern, memberName: String?, roomId: RoomId?, admission: HostAdmission): Room =
        rooms.host(pattern, memberName, roomId, admission)

    public companion object {
        /**
         * As [SeamRoomFactory.derivedPeerId]: the peer id a room hosted with [pattern] over [loom]
         * presents while acting as [actAs], or `null` for the device, whose room presents its loom's
         * own id. A fabric whose joiners are told the host's id out of band must tell them this one.
         */
        public fun derivedPeerId(actAs: ActAs, pattern: Pattern, loom: Loom): PeerId? = PeerIdDerivation.of(actAs, pattern, loom, instance = null)

        /**
         * Production convenience constructor that wires [kotlin.time.Clock.System.now()] as the
         * clock, as [SeamRoomFactory.systemClock] does.
         */
        public fun systemClock(
            loom: Loom,
            scope: CoroutineScope,
            deviceKeyStore: DeviceKeyStore,
            actAs: suspend () -> ActAs,
            heartbeatConfig: HeartbeatConfig = HeartbeatConfig(),
            admitTimeout: Duration = SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT,
            memberInboxCapacity: Int = SeamRoomFactory.DEFAULT_MEMBER_INBOX_CAPACITY,
            reconnectControllerFactory: JoinerReconnectControllerFactory? = null,
        ): SeamHostRoomFactory = SeamHostRoomFactory(
            loom = loom,
            scope = scope,
            clock = { Clock.System.now() },
            deviceKeyStore = deviceKeyStore,
            actAs = actAs,
            heartbeatConfig = heartbeatConfig,
            admitTimeout = admitTimeout,
            memberInboxCapacity = memberInboxCapacity,
            reconnectControllerFactory = reconnectControllerFactory,
        )
    }
}

/**
 * A joining device as one read: the [id] it sends (the app's for the device itself, a persona's own
 * for a persona, and none, `null`, for an ephemeral persona) and its [device] key, taken together by
 * [SeamRoomFactory.joiningDevice] so a room never pairs one with the other's successor.
 */
internal class JoiningDevice(val id: String?, val device: RoomDevice)

/**
 * What [SeamRoomFactory] and [SeamHostRoomFactory] share: building a [SeamRoom] for each entry point.
 * Its joining entry points take the device id as a value the public factory has already read and
 * checked, so only the factory that holds a provider can reach them.
 */
private class SeamRooms(
    private val loom: Loom,
    private val scope: CoroutineScope,
    private val clock: () -> Instant,
    private val deviceKeyStore: DeviceKeyStore,
    private val actAs: suspend () -> ActAs,
    private val heartbeatConfig: HeartbeatConfig,
    private val admitTimeout: Duration,
    private val memberInboxCapacity: Int,
    private val reconnectControllerFactory: JoinerReconnectControllerFactory?,
    private val instance: String?,
    private val entropy: RoomEntropy,
) {
    init {
        // A negative depth would otherwise behave exactly as `0` — no inbox is opened, and
        // [Room.incomingFrom] refuses — while the refusal said `memberInboxCapacity = 0`, which is not
        // what the caller wrote. Refuse at construction instead, where the wrong value is.
        require(memberInboxCapacity >= 0) {
            "memberInboxCapacity must be >= 0, was $memberInboxCapacity: 0 holds nothing and any " +
                "positive depth is how many unread frames a room holds per member"
        }
    }

    suspend fun host(pattern: Pattern, memberName: String?, roomId: RoomId?, admission: HostAdmission): Room {
        KeyAdmission.requireSignable(roomId = roomId)
        val acting = actAs()
        val chosen = PeerIdDerivation.of(acting, pattern, loom, instance)
        val device = RoomDevice.of(deviceKeyStore, acting)
        KeyAdmission.requirePersonaScheme(admission, device.scheme)
        // A chosen id refuses a joiner too old to read it; a device-acting host chooses none.
        val seam = loom.weave(Rendezvous.New(pattern, chosen?.let(OldJoinerRefusal::hostAs)))
        val resolvedRoomId = roomId ?: mintRoomId(seam.selfId)
        return SeamRoom(
            reader = SeamReader(seam, scope),
            role = SessionRole.Host,
            admission = admission,
            // This peer's own roster name. Null → peer-id-derived (see SeamRoom.resolvedMemberName).
            // Deliberately NOT pattern.sessionName — the session name names the session, not this
            // host (#1177).
            memberName = memberName,
            deviceId = null,
            scope = scope,
            clock = clock,
            device = device,
            heartbeatConfig = heartbeatConfig,
            admitTimeout = admitTimeout,
            roomId = resolvedRoomId,
            // Host's own room identity — the value a joiner's Hello.targetRoom must
            // match (or leave null) to be admitted. Null (the Pattern default) means
            // this host declared no room and admits permissively.
            roomKey = pattern.roomKey,
            memberInboxCapacity = memberInboxCapacity,
            reconnectControllerFactory = reconnectControllerFactory,
            entropy = entropy,
        ).also { room -> room.start() }
    }

    /** Reads the key [actAs] names; a store that cannot produce one throws here, to the caller. */
    suspend fun device(actAs: ActAs): RoomDevice = RoomDevice.of(deviceKeyStore, actAs)

    /** [device], refused when [role] names a room id it cannot sign or checks signatures in another scheme. */
    suspend fun hostingDevice(role: AdoptRole.Host, actAs: ActAs): RoomDevice {
        KeyAdmission.requireSignable(roomId = role.roomId)
        return device(actAs).also { KeyAdmission.requirePersonaScheme(role.admission, it.scheme) }
    }

    /**
     * [joining] was read and checked by [SeamRoomFactory.joiningDevice]. [selfId] is the id the room
     * presents, or `null` for the loom's own.
     */
    suspend fun join(tag: Tag, memberName: String?, joining: JoiningDevice, selfId: PeerId?): Room {
        val rendezvous = Rendezvous.Existing(tag, selfId)
        val reader = SeamReader(loom.weave(rendezvous), scope)
        return SeamRoom(
            reader = reader,
            role = SessionRole.Joiner,
            // This peer's own roster name. Null → peer-id-derived (see SeamRoom.resolvedMemberName).
            // Deliberately NOT tag.sessionName — the discovered session name names the session being
            // joined, not this joiner (the #1177 latent-bug fix).
            memberName = memberName,
            deviceId = joining.id,
            scope = scope,
            clock = clock,
            device = joining.device,
            heartbeatConfig = heartbeatConfig,
            admitTimeout = admitTimeout,
            roomId = null,
            // Joiner's declared target room — travels in Hello.targetRoom so the host
            // can reject cross-room admission on a flat fabric. Null (the common case)
            // means the transport already bound the room; the host admits permissively.
            roomKey = tag.roomKey,
            memberInboxCapacity = memberInboxCapacity,
            // Re-weave the same tag, as the same id, on tear. For a resumable [Loom] (e.g.
            // [MuxClientLoom]) this heals the same [seam] handle onto a fresh base; for a
            // non-resumable Loom it is a no-op with respect to auto-resume (see the `reweave` KDoc
            // contract).
            reweave = { reader.seam.viewOf(loom.weave(rendezvous)) },
            entropy = entropy,
        ).also { room -> room.start() }
    }

    /** [device] was read and checked by [hostingDevice]. */
    suspend fun adoptHost(
        reader: SeamReader,
        role: AdoptRole.Host,
        memberName: String?,
        roomKey: String?,
        reweave: (suspend () -> SendOnlySeam)?,
        device: RoomDevice,
    ): Room = adopted(reader, SessionRole.Host, role.admission, memberName, null, device, roomKey, reweave, roomId = role.roomId ?: mintRoomId(reader.seam.selfId))

    /** [joining] was read and checked by [SeamRoomFactory.joiningDevice]. */
    suspend fun adoptJoiner(
        reader: SeamReader,
        memberName: String?,
        roomKey: String?,
        reweave: (suspend () -> SendOnlySeam)?,
        joining: JoiningDevice,
    ): Room = adopted(reader, SessionRole.Joiner, admission = null, memberName, joining.id, joining.device, roomKey, reweave, roomId = null)

    private suspend fun adopted(
        reader: SeamReader,
        role: SessionRole,
        admission: HostAdmission?,
        memberName: String?,
        deviceId: String?,
        device: RoomDevice,
        roomKey: String?,
        reweave: (suspend () -> SendOnlySeam)?,
        roomId: RoomId?,
    ): Room {
        return SeamRoom(
            reader = reader,
            role = role,
            admission = admission,
            memberName = memberName,
            deviceId = deviceId,
            scope = scope,
            clock = clock,
            device = device,
            heartbeatConfig = heartbeatConfig,
            admitTimeout = admitTimeout,
            roomId = roomId,
            roomKey = roomKey,
            memberInboxCapacity = memberInboxCapacity,
            reweave = reweave,
            reconnectControllerFactory = reconnectControllerFactory,
            entropy = entropy,
        ).also { room -> room.start() }
    }

    /**
     * Mints a fresh [RoomId] for a room this factory is about to create — `"<selfId>-room-<ms>-<n>"`.
     *
     * Three parts, each earning its place:
     * - **`selfId`** keeps a log line readable: at a glance, whose room this is. It is also the part
     *   that was *all* there used to be, which is exactly why every room one device hosted collided
     *   (#1594) — `selfId` is stable per device (a durable `DeviceIdStore` value in the field), so it
     *   identifies the host, never the room.
     * - **the clock** — the factory's already-injected [clock], so the id is deterministic under a
     *   virtual test clock, and so the sequence needs no durable storage: it restarts at `0` after a
     *   process restart, but the timestamp has moved, so a fresh run cannot re-mint an id an earlier
     *   run used. (That is a statement about *collisions*, not about resume: see [Room.roomId].)
     *   Deliberately *not* a [kotlin.random.Random] — a required parameter would be a ~96-call-site
     *   mechanical diff, and a defaulted `Random.Default` would be un-injected randomness, banned here.
     * - **the sequence** — the part that actually carries uniqueness when the clock cannot. Two rooms
     *   minted in the same millisecond, or under a frozen test clock, differ only here. It is
     *   **process-wide** rather than per-factory because two factories sharing one clock and one
     *   `selfId` — an ordinary test shape, and reachable in production wherever a peer builds a
     *   second factory over the same device identity — would otherwise both mint at `0`.
     *
     * Not a security boundary and not globally unique: it is unique among the rooms *this process*
     * mints, which is what [Room.roomId] promises. A caller that needs an identity to outlive the
     * process supplies its own via [host]/[adopt].
     */
    private fun mintRoomId(selfId: PeerId): RoomId =
        RoomId("${selfId.value}-room-${clock().toEpochMilliseconds()}-${roomSequence.getAndIncrement()}")
}

/**
 * Size of the [Room.events] replay cache (#692). Large enough to retain the startup-window
 * membership burst (the per-connection host room emits a single [MembershipEvent.Joined]; a
 * mesh room may admit several peers near-simultaneously) so a late subscriber can't miss it,
 * yet bounded so a long-lived room never accumulates unbounded history.
 */
private const val MEMBERSHIP_EVENT_REPLAY = 64

/**
 * Width, in bytes, of the random membership id a host mints per admission (#3215): 128 bits, so two
 * admissions never share one by chance.
 */
private const val MEMBERSHIP_ID_BYTES = 16

/**
 * How many signature checks a host makes on the passes of one Proof (#3222), once the passes whose
 * fields already rule them out are set aside. Anyone who is sent a challenge may send a Proof. An
 * honest device presents two per subject per signing device — its pass for this room and its pass for
 * any room of this host — so four for a persona joiner of a host acting as its device, and two more
 * for each further device of a persona host that ever hosted it (personas Task 5.5). Presented newest
 * first, so a cap reached checks the likeliest good ones; a pass from a device the host's persona no
 * longer holds valid is set aside before the cap, as a pass for another room is.
 */
private const val MAX_PRESENTED_PASSES = 8

/** Why a joiner drops a roster entry its host's first `Welcome` refuted (#4123). */
private const val REFUTED_ENTRY = "roster-entry-refuted: signed by a key the host's Welcome did not prove"

/**
 * Buffer depth of [Room.incoming] — how far behind a subscriber of that one shared stream may fall
 * before [SeamRoom] drops what it cannot hand over.
 *
 * Its own number, deliberately: the per-member hold has its own depth
 * ([SeamRoomFactory.memberInboxCapacity]) that a consumer sets, and for a while both read off one
 * public constant — which made turning the per-member hold off look as though it would shrink this too.
 */
private const val INCOMING_BUFFER = 64

/**
 * Capacity of **one recipient's** relay lane (#1994; per-recipient since #2048). Deep enough to hold
 * several `Quilter` deltas in flight for that recipient, shallow enough that a wedged link cannot
 * accumulate unboundedly — past which [kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST] sheds
 * that recipient's stalest frame, which anti-entropy heals.
 *
 * **The number did not change when the keying did, and that is the point.** Its own KDoc always
 * described a *per-recipient* depth ("several `Quilter` deltas in flight per recipient") while the
 * buffer it sized was shared by the whole room — so on an N-spoke star it was over-provisioned for
 * one wedged spoke and under-provisioned for N healthy ones at the same time. Keeping 64 per lane
 * makes the constant mean what it says. The cost is that the room's worst-case buffered frames are
 * now `64 × spokes` rather than 64; that is the honest price of isolation, it is still bounded, and
 * it is bounded by a quantity (the roster) the room already bounds — `relayLanes.keys` is a **subset
 * of** `admittedById.keys`, which the lane factories' membership check and `discardLanes` maintain
 * jointly. Without that check a departed peer's lane would survive its eviction and the bound would
 * be the roster *plus every peer that ever left*, i.e. no bound at all on a long-lived host.
 */
private const val RELAY_FORWARD_CAPACITY = 64

/** The reason a host refuses a persona its statements and cache do not hold the joiner's key valid for. */
private const val PERSONA_UNPROVEN = "persona-unproven: the statements shown do not hold the key valid for its persona"

/** The reason a host refuses a joiner whose version-2 Welcome it could not sign (spec § A9). */
private const val UNSIGNED_WELCOME = "host-failed: the host could not sign its Welcome"

/** How a room whose seam reader failed names its ending, ahead of the failure itself (#4340). */
private const val READER_FAILED = "seam reader failed"

/** The most a leave waits for its `Goodbye` to be sent, however long the heartbeat interval is (#3043). */
private val MAX_GOODBYE_BUDGET = 5.seconds

/** The reason a host refuses a joiner whose delegation its platform could not check. Retryable. */
private const val DELEGATION_UNCHECKED = "host-failed: the host could not check the delegation"

/**
 * One read of what a joiner shows beside its proof may take this share of the admit timeout: a quarter,
 * 7.5 of the default 30 seconds. See `SeamRoom.shownOrNone`.
 */
private const val SHOWN_READ_SHARE_OF_ADMIT = 4

/** The reason a host refuses a persona proof among whose statements is one in an algorithm it cannot read (spec § A1). */
private const val UNSUPPORTED_ALGORITHM = "unsupported-algorithm: a persona statement shown uses an algorithm this host cannot read"

/**
 * [Seam]-backed [Room] implementation.
 *
 * Owns the admit-protocol state: a map of admitted peers (keyed by [PeerId]),
 * the mutable [roster], and [events]/[incoming] shared flows.
 *
 * Two coroutines run per room (both parented to the provided [scope]):
 * 1. **Receiving** — takes every frame from its [SeamReader], the one collector of [Seam.incoming],
 *    from [start] on ([receive]). Handles the admit protocol
 *    (Hello/Welcome), routes application frames to [incoming], filters heartbeat frames
 *    from application delivery, and fans incoming swatches out to [rawIncoming] so that
 *    per-peer [HeartbeatPartitionDetector]s can subscribe without contending for the channel.
 * 2. **Torn watcher** — observes [Seam.state] for a [SeamState.Torn] transition. On the **host**
 *    it evicts all peers and closes cleanly; on a **joiner** it hands off to the
 *    [JoinerResumeMachine], which either resumes over a re-woven base within the reconnect
 *    window or falls to terminal [MembershipEvent.HostLost] — see the `reweave` constructor
 *    parameter (#1037).
 *
 * The reader outlives a reconnect. A link that heals in place keeps its stream, which the reader goes on
 * reading; a `ResumableChannel.incoming` ends with its generation, and the reader then reads the healed
 * one (#4334).
 *
 * Additionally, a [HeartbeatPartitionDetector] is launched per admitted peer when the
 * admit handshake completes. The detector subscribes to [rawIncoming] (filtered by sender)
 * so it processes heartbeat ping/pong frames independently of [receive].
 *
 * Partition event semantics by role:
 * - **Joiner**: a host transport close (transport `Torn`, or a heartbeat `TransportClosed`)
 *   attempts an in-window resume before falling to [MembershipEvent.HostLost] (#1037).
 *   [PartitionEvent.PeerLost] of the host (window expired) → [MembershipEvent.HostLost] + terminal.
 *   [PartitionEvent.PeerLost] of a non-host → [MembershipEvent.Left(PartitionExpired)].
 * - **Host**: [PartitionEvent.PeerLost] of any joiner → [MembershipEvent.Left(PartitionExpired)].
 * - Both roles: [PartitionEvent.PeerUnresponsive] → [MembershipEvent.Partitioned];
 *   [PartitionEvent.PeerRecovered] → [MembershipEvent.Recovered]. On the host these also fan
 *   out an authoritative [AdmitMessage.Paused] / [AdmitMessage.Unpaused] to the other members,
 *   so a member with no heartbeat edge to the paused peer (a star topology's other joiners)
 *   sees the same events a mesh peer detects for itself (#1557). Receipt is idempotent, so a
 *   mesh peer that detects locally *and* receives the fan-out emits once. A pause ended by a
 *   resume fans out the same [AdmitMessage.Unpaused], so those members see `Recovered` (#2908).
 * - **Clean leave** (a peer's [AdmitMessage.Goodbye]): the host evicts with
 *   [MembershipEvent.Left(Normal)] and propagates an authoritative [AdmitMessage.Farewell]
 *   to every remaining member ([propagateFarewell]), so joiners also evict promptly with
 *   `Normal` instead of waiting out the heartbeat window (#1292). The detector paths above
 *   remain the fallback for peers that vanish without a Goodbye.
 *
 * **Terminal state**: once [MembershipEvent.HostLost] fires, [broadcast] and [sendTo]
 * become silent no-ops. No auto-election is performed.
 *
 * **Thread safety**: all mutable membership state (`admittedById`, `closed`, `hostLost`,
 * `hostPeerId`, `admissionFailed`, `admitDeadlineJob`, `detectors`,
 * `channelViews`, `admitLanes`, `relayLanes`, `episodeDetectedAtMs`) is guarded by an atomicfu
 * [reentrantLock]. The joiner-side reconnect state (`pendingResume`, `reconnecting`,
 * `reconnectJob`) lives in [JoinerResumeMachine], which **shares the same lock instance**
 * (see [resumeMachine]).
 * Critical sections perform only synchronous map/field operations; all suspend calls (sends,
 * broadcasts, re-weave, awaiting `Woven`, resume) are made outside the lock.
 *
 * [start] must be called by [SeamRoomFactory] after construction to launch these loops.
 */
// Shared constant roster for a room whose seam carries no attestation concept — never mutated.
private val EMPTY_ATTESTED_ROSTER: StateFlow<Map<PeerId, Principal>> =
    MutableStateFlow<Map<PeerId, Principal>>(emptyMap())

/**
 * Which partition episode a refined reconnect deadline is *about* — the discriminator
 * `SeamRoom.refineWindow` needs to reject an announcement that belongs to an episode the member
 * already recovered from and re-entered (#1781).
 *
 * A sealed pair rather than a nullable instant, because the two sources genuinely differ and the
 * difference is worth reading at each call site: a `null` would say only "no check here" and would
 * hide which of the two lanes is unprotected and why.
 */
private sealed interface WindowEpisode {
    /**
     * The announcement names the episode detected at [atMs] — the value the controller was handed
     * in [JoinerReconnectController.onPeerUnresponsive] and echoed back on
     * [JoinerReconnectEvent.WindowOpened].
     */
    data class Detected(val atMs: Long) : WindowEpisode

    /**
     * The announcement carries no episode identity: an inbound [AdmitMessage.Paused], whose wire
     * format has no such field. That lane is protected instead by the per-recipient admit lane
     * (#1800/#2048), which makes the host's own enqueue order the wire order, so a refinement cannot
     * be overtaken by the estimate that preceded it. What remains uncovered there is a *lost*
     * refinement — the fan-out is best-effort and there is no anti-entropy behind it — which the
     * drop log exists for and which episode identity on the wire would be the fix for.
     */
    data object Unidentified : WindowEpisode
}

/**
 * What `SeamRoom.refineWindow` decided about one incoming reconnect deadline.
 *
 * It exists so the decision can be reached under the lock and *acted on* outside it — specifically
 * so [StaleEpisode], the only outcome that discards a value a consumer supplied, can be logged
 * rather than vanishing into a bare `return` from the critical section (#1781).
 */
private sealed interface RefineVerdict {
    /** The deadline moved; announce it (and, on a host, re-fan it). */
    data object Applied : RefineVerdict

    /** The member is not [Liveness.Partitioned] — recovered, or gone. The documented no-op. */
    data object NotPartitioned : RefineVerdict

    /** The announced deadline is the one already held. Nothing to say. */
    data object Unchanged : RefineVerdict

    /**
     * The announcement named partition episode [announced] while this room holds [held] (null when
     * it holds none) — so the deadline belongs to an episode that is over, and applying it would
     * move the level backwards.
     *
     * Both instants are carried rather than a flag because they are what tells the two causes apart:
     * a real late announcement leaves [held] at some *other* genuine detection instant, whereas a
     * hold policy that fails to echo the `at` it was handed produces an [announced] that matches no
     * [held] this room will ever record.
     */
    data class StaleEpisode(val held: Long?, val announced: Long) : RefineVerdict
}

/**
 * A membership `SeamRoom.detachMember` removed, whose inbox is closed once the caller has released the
 * room lock: closing can resume a collector inline, which may call back into the room. A re-admission
 * owns a different inbox. Closed after the departure is published.
 */
private class DetachedMember(private val inbox: MemberInbox?) {
    fun close() {
        inbox?.close()
    }
}

/**
 * One membership a host admitted (#3215, #3220).
 *
 * - [id] is opaque, sent on the member's direct `Welcome`; a restore keeps it and every other seating
 *   mints a new one.
 * - [admittedAtMs] is when the host admitted it, in epoch milliseconds: what a revocation's cutoff is
 *   compared with, so a device revoked after this instant gets no held-seat restore and no further
 *   pass (Decided 14). A takeover under a new id inherits it, as it inherits the seat, so a takeover cannot launder a
 *   revocation.
 * - [terms] are the ones every pass it is issued carries (#3221): what the host's policy admitted it
 *   on, or, for a device let back in on its pass, the terms that pass carried (#3222), so a friend's
 *   no-expiry pass is not cut back to the room's default by its own return. A takeover inherits them.
 * - [lastPass] is the latest pass the host signed it, null before the first, whether or not it reached
 *   the device. Written under the room lock once a pass is signed; read when the membership leaves,
 *   for its departed record ([us.tractat.kuilt.session.admit.DepartedMembers]), which keeps it while it
 *   is good and lets the device back in on it (Decided 34, #3745). A takeover inherits it.
 * - [lastSentNotAfter] is when the latest pass the device is known to hold runs out (#3711): the last
 *   one the host sent it without the send throwing, under the room lock. A restore keeps it with the
 *   membership, a takeover inherits it, and a return on a pass starts from the pass presented, so a
 *   seating whose own pass failed still closes its retries in on the pass the device holds. Null when
 *   the device is known to hold none.
 * - [passForm] is who its passes are issued as and to (personas Task 5.5), fixed when it is admitted:
 *   a takeover inherits it, as it inherits the seat.
 * - [rosterWelcome] is what became of the roster `Welcome` that names it to the other members, signed
 *   once for the membership (#4123): every lane's copy and every later burst's bootstrap `Welcome`
 *   are that one outcome. Completed once, by the first of its seating burst, a waiter that gave up
 *   ([RosterSigning.Unsigned]), or the membership's end ([RosterSigning.Gone]); thread-safe on its own,
 *   so it is read without the room's lock. A takeover's membership signs its own, since it names
 *   another peer id.
 */
private class Membership(val id: String, val admittedAtMs: Long, val terms: GrantTerms, val passForm: PassForm) {
    /** Guarded by the room's lock. */
    var lastPass: Grant? = null

    /** Guarded by the room's lock. */
    var lastSentNotAfter: Long? = null

    val rosterWelcome: CompletableDeferred<RosterSigning> = CompletableDeferred()
}

/**
 * **Joiner only.** What [SeamRoom]'s roster check made of a `Welcome` (#4123): refused, or passed,
 * and if passed, whether only on a challenge the joiner answered, which anyone can sign, so the entry
 * it adds is checked again at the host's first direct `Welcome`.
 */
private sealed interface RosterCheck {
    /** Dropped: unsigned, signed by another key or for another room, rewritten, or unchecked. */
    data object Refused : RosterCheck

    /**
     * May go on to be taken. [provisionalUnder] is the challenge it was checked against when no direct
     * `Welcome` had been taken from its sender yet, and `null` when one had, or when the `Welcome`
     * names the joiner or the host itself.
     */
    class Passed(val provisionalUnder: Challenge?) : RosterCheck
}

/** Whether [this] and [other] name one host key and one room: what a roster entry is signed under. */
private fun Challenge.signsAsTheSameHost(other: Challenge): Boolean = hostKey == other.hostKey && roomId == other.roomId

/**
 * What became of one membership's roster `Welcome` (#4123), the outcome every party that sends it
 * shares, so no member is told of a seat another member is not.
 */
private sealed interface RosterSigning {
    /** Signed: [welcome] carries the host's [HostRosterEntry]. */
    class Signed(val welcome: AdmitMessage.Welcome) : RosterSigning

    /**
     * Not signed: the signer failed, or did not answer within the room's signing budget. Nobody is
     * told of the seat, and its burst refuses the joiner.
     */
    data object Unsigned : RosterSigning

    /** The membership ended before its `Welcome` was signed: there is no seat left to name. */
    data object Gone : RosterSigning
}

/**
 * Who one membership's passes are issued as, and to (personas Task 5.5).
 *
 * - [authority] is the host's own key, or, for a host acting as a persona, that persona signed by the
 *   device hosting now ([GrantAuthority.Persona]): any valid device of the persona then honours it.
 * - [subject] is the member's key, or, for a member admitted as a persona, that persona
 *   ([GrantSubject.Persona]): any valid device of it then comes back on it.
 * - [persona] is the persona the member was admitted as, `null` for its device. Every pass it is
 *   issued pins it in the host's persona cache until the pass runs out, whichever subject the pass
 *   names, so news the host heard for it is never evicted while a pass may come back (#4101, I3,
 *   #4159).
 * - [basis] is the delegation the member was admitted on, `null` for one admitted as itself (#4261). It
 *   is what the host's policy vetted, so the seat, and every pass it is issued, renewals and a
 *   takeover's included, is good only beside a delegation that matches it.
 */
private class PassForm(val authority: GrantAuthority, val subject: GrantSubject, val persona: PersonaId?, val basis: GrantBasis?)

/**
 * One admitted peer's liveness [detector] and the [job] that owns its coroutines, held as one entry
 * so that neither can be registered, or removed, without the other. The job identifies the
 * membership a `PeerLost` is about; the detector is read for its
 * [HeartbeatPartitionDetector.lastHeard], the key → seat table's last contact (#3213), so the room
 * stamps no time of its own under its lock on every inbound frame.
 */
private class DetectorHandle(val job: Job, val detector: HeartbeatPartitionDetector)

/**
 * What `SeamRoom.handleWindowExpired` decided about one [JoinerReconnectEvent.WindowExpired].
 *
 * The sibling of [RefineVerdict], and it exists for a stronger reason than that one does: the two
 * things an expiry drives — an authoritative `Farewell` to every other member, and the local
 * eviction — used to be two statements with one guard between them, so a recovery landing in the
 * gap evicted a healthy member everywhere but the host (#2556). Reaching a single verdict under a
 * single acquisition of the lock is what makes them one decision. The section that decides also
 * evicts and enqueues the `Farewell` on every other member's lane, neither of which suspends; only
 * the inbox close and the log line follow it.
 */
private sealed interface ExpiryVerdict {
    /**
     * The window really did run out for the episode this room holds, and the seat was [evicted] in
     * the section that decided so. Fan out.
     */
    class Expired(val evicted: DetachedMember) : ExpiryVerdict

    /**
     * The member is gone already — normally because the detector's [PartitionEvent.PeerLost] won
     * the race to the same instant. Nothing to evict, but the `Farewell` still goes out: see
     * `SeamRoom.handleWindowExpired` for why gating it on membership would make #1557 a coin toss.
     */
    data object AlreadyGone : ExpiryVerdict

    /**
     * The member is [Liveness.Connected], so the expiry is stale and neither the fan-out nor the
     * eviction may run. Either the membership the window was opened for came back inside it (#2556),
     * or, when [readmitted], that membership is over and a newer one holds the id: a Proof released
     * the seat and seated its joiner afresh before the expiry was handled (#3212).
     */
    data class Recovered(val readmitted: Boolean) : ExpiryVerdict

    /**
     * The expiry named partition episode [announced] while this room holds [held] (null when it
     * holds none), so it belongs to an episode that is over and the member's *current* window has
     * not run out.
     *
     * Both instants are carried, not a flag, for [RefineVerdict.StaleEpisode]'s reason: they are
     * what tells a genuine late expiry apart from a hold policy that fails to echo the `at` it was
     * handed.
     */
    data class StaleEpisode(val held: Long?, val announced: Long) : ExpiryVerdict
}

internal class SeamRoom(
    private val reader: SeamReader,
    role: SessionRole,
    /**
     * **Host only, and required for a host.** Decides every newcomer whose proven key holds no seat
     * to restore ([SeatDecision.Vetted]), and carries the revocations a held seat is checked against
     * (#3220). Null for a joiner, which decides nothing; construction refuses a host without one and a
     * joiner with one. [SeamRoomFactory] takes it from [RoomFactory.host] or [AdoptRole.Host], so a
     * caller outside this module cannot reach the mismatch.
     */
    private val admission: HostAdmission? = null,
    /**
     * This peer's **own** roster name — the label other members see for this peer. Null means
     * "derive from the peer id" ([resolvedMemberName]); it is never derived from the session name
     * ([us.tractat.kuilt.core.Pattern.sessionName] / [us.tractat.kuilt.core.Tag.sessionName]),
     * which names the *session*, not this member (#1177).
     */
    private val memberName: String? = null,
    /**
     * **Joiner only, and required for a joiner.** The id this peer sends in its
     * [AdmitMessage.Hello], which the host records as the member's [MemberIdentity.deviceId]: the
     * app's id for the device, or a persona's own id for a room acting as a persona. Null for a host,
     * which sends no `Hello`. [SeamRoomFactory] picks it in [SeamRoomFactory.joiningDevice] for every
     * joining entry point, and [SeamHostRoomFactory] cannot
     * join, so a caller outside this module cannot build a joiner without one (#3868). Defaulted
     * only so the tests here that build a room directly still compile.
     */
    private val deviceId: String? = null,
    private val scope: CoroutineScope,
    private val clock: () -> Instant,
    /**
     * This device: its key store, and the key already read from it (see [RoomDevice] for why the room
     * never reads the store for its key). Required, so a test that builds a room directly chooses its
     * device just as a factory's caller does. A joiner names [RoomDevice.key] in every
     * [AdmitMessage.Hello], and a host names it in the host-intro [AdmitMessage.Welcome] (#3210).
     */
    private val device: RoomDevice,
    private val heartbeatConfig: HeartbeatConfig,
    /**
     * **Joiner only.** Admit deadline: if no [AdmitMessage.Welcome] admits this joiner within
     * this window after its `Hello`, the room fails loudly with
     * [MembershipEvent.AdmissionFailed] ([AdmissionFailure.TimedOut]) instead of hanging (#1178).
     *
     * Defaulted so tests that construct [SeamRoom] directly still compile; [SeamRoomFactory]
     * always passes its configured value. Ignored on the host side.
     */
    private val admitTimeout: Duration = SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT,
    /**
     * The room identity this room is **born with**. Non-null for hosts (minted — or supplied by the
     * caller — at room creation); null for joiners, which learn it from the host's
     * [AdmitMessage.Welcome].
     *
     * Deliberately a plain constructor parameter, not a property: the property of this name is the
     * [Room.roomId] level, which a joiner *moves* on admission. This seeds it.
     *
     * Required for a host — construction throws without one — because a host signs it into every
     * challenge it sends (#3211). Defaults to null for a joiner. [SeamRoomFactory] always passes the
     * host's minted-or-supplied id.
     */
    roomId: RoomId? = null,
    /**
     * Room identity for the admit gate (A2, #1172). Its meaning depends on [role]:
     *
     * - **Host:** this room's own stable key ([us.tractat.kuilt.core.Pattern.roomKey]).
     *   A joiner's [AdmitMessage.Hello.targetRoom] is admitted only if it is null
     *   (permissive — the transport bound the room) or equal to this key; a non-null
     *   mismatch is rejected with [AdmitMessage.Reject] `"room-mismatch: …"`. This is
     *   the structural guard against cross-room admission on a flat fabric (a shared
     *   [us.tractat.kuilt.core.InMemoryLoom] where one mesh carries several rooms).
     * - **Joiner:** the target room to advertise in [AdmitMessage.Hello.targetRoom]
     *   ([us.tractat.kuilt.core.Tag.roomKey]).
     *
     * Null (the default) is permissive on both sides: a host without a declared room
     * key can't gate; a joiner without one names no target and is admitted anywhere. A host
     * without one also signs no target into its version-2 challenge, so a joiner that named
     * one refuses it rather than take an unchecked echo for the room it asked for (F4, #4086).
     */
    private val roomKey: String? = null,
    /**
     * How many unread frames this room holds per member for [incomingFrom] (#2802), and `0` to hold
     * nothing — see [SeamRoomFactory.memberInboxCapacity], which is where a consumer sets it.
     *
     * Defaulted so tests that construct [SeamRoom] directly still compile; [SeamRoomFactory] always
     * passes its configured value.
     */
    private val memberInboxCapacity: Int = SeamRoomFactory.DEFAULT_MEMBER_INBOX_CAPACITY,
    /**
     * **Joiner only.** Re-weaves the underlying fabric after a transport tear, so the joiner
     * can attempt an in-window resume instead of going straight to terminal
     * [MembershipEvent.HostLost] (#1037).
     *
     * **Required Loom contract — same-instance heal.** Invoking this lambda must *heal the same
     * [seam] instance*: the [Loom] must return a stable, resumable handle whose [Seam.selfId] is
     * frozen and whose underlying channel is re-pointed onto a freshly-woven base. [MuxClientLoom]'s
     * `ResumableChannel` satisfies this: `loom.join(tag)` on a torn base re-weaves the base once and
     * returns the same handle, so this room's [seam] transitions back out of [SeamState.Torn]. A
     * fabric whose seam re-forms by itself without ever reading `Torn` satisfies it by answering a
     * repeat of the rendezvous with that live seam, which is what `NwLoom` does.
     *
     * The [JoinerResumeMachine]'s reconnect loop checks exactly that — after re-weave, whether
     * [seam] left `Torn` — to tell a resumable loom from a non-conforming one; the [reweave] lambda
     * being non-null is **not** that signal. A [Loom] that mints a *new* seam per `join` does
     * **not** satisfy the contract: the heal is invisible to this room (it keeps its original
     * [seam]), so the re-wove seam is closed and the room falls to [MembershipEvent.HostLost].
     *
     * Null (the default) only for hosts and for joiners constructed directly without resume support.
     * **[SeamRoomFactory.join] always supplies a `reweave`** (the join's own rendezvous, woven again,
     * so the room presents the same id) regardless of
     * whether the loom is resumable, so for factory-created joiners the same-instance-heal check —
     * not `reweave == null` — is what decides resumable vs. non-resumable at tear time.
     */
    private val reweave: (suspend () -> SendOnlySeam)? = null,
    /**
     * **Host only.** Optional override for the per-joiner reconnect-window controller (#1614).
     *
     * When non-null (and this room is a host with a [roomId]), invoked once here with [roomId],
     * [scope], and [clock] to build the [JoinerReconnectController] this room drives. Lets a host
     * application substitute its own hold policy — e.g. a predicate/unbounded hold that keeps a
     * seat while a durable rejoin record exists. When null (the default), the room builds the
     * standard [DefaultJoinerReconnectController] with the [heartbeatConfig]-derived window.
     */
    private val reconnectControllerFactory: JoinerReconnectControllerFactory? = null,
    /**
     * Where this room draws its nonces, membership ids and pass ids. Defaulted so tests that construct
     * [SeamRoom] directly still compile; [SeamRoomFactory] always passes its own.
     */
    private val entropy: RoomEntropy = RoomEntropy.Secure,
) : Room {
    private val seam: SendOnlySeam = reader.seam

    override val selfId: PeerId = seam.selfId

    /** This peer's roster name: the caller-supplied [memberName], else its own peer id. */
    private val resolvedMemberName: String get() = memberName ?: selfId.value

    private val _role = MutableStateFlow(role)
    override val role: StateFlow<SessionRole> = _role.asStateFlow()

    /**
     * This room's identity, seeded from the constructor parameter of the same name.
     *
     * A host is born knowing it. A joiner starts null and moves **once**, in [handleWelcome], when
     * the host's `Welcome` carries the id.
     */
    private val _roomId = MutableStateFlow(roomId)
    override val roomId: StateFlow<RoomId?> = _roomId.asStateFlow()

    /**
     * The id this room was **constructed** with — the host's minted-or-supplied [RoomId], or null
     * for a joiner. Distinct from [roomId], which a joiner moves on admission; this one never
     * moves, so it is what the host-only [reconnectController] is built from.
     */
    private val constructedRoomId: RoomId? = _roomId.value.also { id ->
        require(id != null || role != SessionRole.Host) { "a host room needs a roomId: it signs it into every challenge" }
        require((admission != null) == (role == SessionRole.Host)) {
            "a host room needs a HostAdmission and a joiner room takes none; role=$role"
        }
    }

    /**
     * Guards every mutation of the plain membership state:
     * `admittedById`, `_roster`, `_rosterPeers`, `closed`, `hostLost`, `hostPeerId`,
     * `detectors`, `channelViews`, `admitLanes`, `relayLanes`, `episodeDetectedAtMs` — and, shared with
     * [JoinerResumeMachine] (which is handed this same instance), the joiner-side resume state.
     *
     * Multiple coroutines (`runMainLoop`, `runTornWatcher`, the resume machine's reconnect
     * attempt, `runReconnectEventLoop`, per-peer detector collectors, `scope.launch { handleProof }`)
     * may run under a multithreaded dispatcher and all
     * read-modify-write that state. This reentrant lock serialises them.
     *
     * Critical sections are pure synchronous map/field operations (µs); all suspend calls
     * (`seam.sendTo`, `seam.broadcast`) run outside the lock — the lock is never held
     * across a suspension point.
     */
    private val lock = reentrantLock()

    // Admitted members (excluding self), keyed by PeerId for O(1) lookup.
    private val admittedById = mutableMapOf<PeerId, Member>()

    /**
     * The detection instant most recently handed to
     * [JoinerReconnectController.onPeerUnresponsive] for each peer (#1781) — the identity of the
     * partition episode a [JoinerReconnectEvent.WindowOpened] must name to be applied. Guarded by
     * [lock] and written in the same critical section as the level itself; reaped with the member in
     * [detachMember].
     *
     * **Not "the episode of every partitioned member":** it is written only by [markPartitioned], so
     * on a joiner a member paused by an inbound [AdmitMessage.Paused] ([handlePaused]) is
     * [Liveness.Partitioned] with no entry here at all. Harmless, because only
     * [WindowEpisode.Unidentified] reaches [refineWindow] on that path and it never consults this
     * map — but the map and the level do genuinely disagree there, and a reader should not be told
     * otherwise.
     *
     * A [JoinerReconnectEvent.WindowOpened] echoes that instant back as
     * [JoinerReconnectEvent.WindowOpened.detectedAt], and [refineWindow] applies the announcement
     * only when the two agree. Without it the only question available is *"is this peer partitioned
     * now?"*, which is true both for an announcement about the current episode and for one about an
     * episode the peer already recovered from and re-entered — and the latter moves the deadline
     * **backwards**, so a seat counts down to an instant the host is no longer holding it to.
     *
     * **Not [Liveness.Partitioned.since].** Today the two agree on every reachable host path: host
     * re-detection *within* one episode is unreachable — see
     * `WindowLevelTest.reDetectionReEmitsWindowOpenedWithoutRegressingTheDeadline`'s KDoc for why —
     * so `existing` is always null at [markPartitioned] on a host and `since` is always the same
     * `at`. But `since` is a **public contract field defined never to drift** on a re-detection,
     * while [markPartitioned] re-arms the host window from the *new* `at`. Keying this gate on it
     * would couple the gate to a promise made for an unrelated purpose, and would break *silently* —
     * dropping an injected hold policy's refinements (#1614) — the day re-detection becomes
     * reachable. It also stays out of [Liveness.Partitioned] itself: this is bookkeeping about who
     * was told what, not a fact about the member that belongs on the public roster surface.
     *
     * An entry survives recovery unread — [refineWindow] rejects any announcement for a member that
     * is not partitioned before it consults this map — and the next episode overwrites it.
     */
    private val episodeDetectedAtMs = mutableMapOf<PeerId, Long>()

    /**
     * **Host only.** For each partitioned member, the partition episode whose
     * [JoinerReconnectEvent.WindowOpened] this room has seen from its controller: the episode the
     * controller is known to be holding a window for. Written by [refineWindow] when an announcement
     * names the current episode, reaped with the member, guarded by [lock].
     *
     * A Proof's restore reads it ([settleRestore]). Until the controller has announced the current
     * episode's window it may still hold the previous one, spent or expired — the default controller
     * opens a window on a launched coroutine after the partition — and a refusal read from that state
     * is about an episode that is over. The controller's own state cannot be fixed instead: forgetting
     * a spent or expired window would make it answer `WindowNotYetOpen` where a resume must hear
     * `WindowClosed` (#1572).
     */
    private val windowOpenedEpisodeMs = mutableMapOf<PeerId, Long>()

    /**
     * **Host only.** The ids whose seat a new id of the same key took over, so their Hello is answered
     * with a [RejectCode.Superseded] `Reject` rather than a challenge (#3159, Task 1.7; Decided 32): see
     * [SupersededIds].
     * Guarded by [lock]; written by [supersedeSeat] and [admitMember], read by the Hello gate.
     */
    private val supersededIds = SupersededIds()

    /**
     * **Host only.** The peer id each departed member's key last held and the last pass the host
     * signed that membership, kept while that pass is good (#3222, #3745): what a device returning on
     * a pass is announced with ([ReturningMark.previousId]), and a pass it may come back on though its
     * link lost it (Decided 34). Good includes not voided by [HostAdmission.revocations], a revocation
     * made after the departure included (#3762). Guarded by [lock]; written by [detachMember], read by
     * [returnPass], taken by [admitReturning], and cleared by [leave]. Null on a joiner.
     */
    private val departedMembers: DepartedMembers? = admission?.let { DepartedMembers(it.revocations) }

    /**
     * **Host only.** How this host checks a pass issued as itself: against its own device key, the one
     * it issues key passes with, its [HostAdmission.revocations] (Decided 17), and its
     * [HostAdmission.personas], which is how a pass naming a guest's persona is matched to the device
     * presenting it (personas Task 5.5). Built here from the room's own key rather than taken from a
     * caller, so the key that issues and the key that checks cannot differ. Null on a joiner.
     */
    private val keyTrust: GrantTrust? = admission?.let { GrantTrust(GrantHost.Key(device.key.id), it.revocations, it.personas, device.scheme) }

    /**
     * **Host only, acting as a persona.** How this host checks a pass issued in its persona's name, by
     * whichever of the persona's devices hosted then: trusted while that device is valid for the
     * persona in [HostAdmission.personas] at the check (spec Decided 22, personas Task 5.5). The
     * cache holds this host's own persona because [cacheOwnPersona] merges it before every check.
     * Null on a joiner, and on a host acting as its device or an ephemeral persona, which issues its
     * passes as its key and trusts no persona's ([RoomDevice.passPersona]).
     */
    private val personaTrust: GrantTrust? = admission?.let { a ->
        device.passPersona?.let { GrantTrust(GrantHost.Persona(it), a.revocations, a.personas, device.scheme) }
    }

    /**
     * **Host only.** How this host checks the delegation an agent shows beside its proof (#4261), against
     * [HostAdmission.personas] and what that cache has heard of the person. Null on a joiner.
     */
    private val delegationTrust: DelegationTrust? = admission?.let { DelegationTrust(it.personas, device.scheme) }

    init {
        // The entry points refuse this before they open a seam; this is the backstop for a room built
        // any other way.
        KeyAdmission.requirePersonaScheme(admission, device.scheme)
    }

    /**
     * **Host only.** For each seat a Proof exchange is asking the window controller about, that
     * exchange's claim, held from the pass that decided to ask until the pass that acts on the
     * answer (#3213). Guarded by [lock]; written only by [claimOrRelease] and [releaseWindowClaim].
     *
     * One asker per seat is what keeps two answers about one seat from existing at once. A new id
     * asks about the seat it would take over, not about itself, so two tabs of one device coming back
     * under two new ids ask about the same seat. Without the claim the second ask is refused, since
     * the first spent the window, and that refusal releases the seat the first exchange was just
     * given. A second exchange that finds the seat claimed does
     * not ask: it waits for the claim to be released ([SeatOutcome.AwaitWindow]) and decides again,
     * against the seat as the first exchange left it.
     *
     * An exchange holds at most one claim, and none while it waits, so two exchanges cannot wait on
     * each other.
     */
    private val windowClaims = mutableMapOf<PeerId, WindowClaim>()

    /**
     * **Host only.** Each current member's [Membership]: its opaque id, minted when the membership was
     * admitted and sent on its direct `Welcome` as [AdmitMessage.Welcome.membership] (#3215), when it
     * was admitted, and the terms its pass is to be issued on (#3220). Guarded by [lock].
     *
     * The invariant: `memberships.keys` equals `admittedById.keys` whenever [lock] is free.
     * [admitMember] adds an entry in the critical section that admits the member (and none on a
     * closed room, which admits nobody), [detachMember] drops it in the one that removes it, [leave]
     * clears it with the roster, and nothing else writes it. So a restore ([restoreSeat]) sends the id
     * the seat already had, and every new admission, a takeover under a new id included, sends a new
     * one. A joiner that compares the two learns whether its own seat came back.
     *
     * Bounded by the live roster, so a fabric that mints a fresh id per connection does not grow it.
     */
    private val memberships = mutableMapOf<PeerId, Membership>()

    /**
     * **Host only.** Each member's pass-renewal loop ([renewGrants], #3221), started once its direct
     * `Welcome` is sent and restarted by every later one. Guarded by [lock]; a loop leaves with its
     * membership ([detachMember]) and with the room ([leave]), so `grantRenewals.keys ⊆
     * memberships.keys` whenever [lock] is free.
     */
    private val grantRenewals = mutableMapOf<PeerId, Job>()
    private val _roster = MutableStateFlow<Set<Member>>(emptySet())
    override val roster: StateFlow<Set<Member>> = _roster.asStateFlow()

    /**
     * Roster-first read (mirroring `GameSession.attestedPrincipals`): when the underlying [seam]
     * carries a [us.tractat.kuilt.core.PrincipalRoster] (the mux-hub `RoomHubSeam`), expose its live map; otherwise a
     * constant empty roster (the 2-peer relay path surfaces principals via [Member.principal]).
     */
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>>
        get() = seam.attestedPrincipals ?: EMPTY_ATTESTED_ROSTER

    /**
     * Admitted roster as a [StateFlow] of [PeerId]s, including self.
     *
     * Updated with [_roster] under [lock] by [addToRoster], [detachMember] and [leave].
     * Used by [RoomChannelSeam.peers] to provide the admit-gated peer set to consumers such as
     * [us.tractat.kuilt.quilter.Quilter].
     */
    private val _rosterPeers = MutableStateFlow<Set<PeerId>>(setOf(selfId))
    internal val rosterPeers: StateFlow<Set<PeerId>> = _rosterPeers.asStateFlow()

    /** The underlying seam's state — forwarded to channel views. */
    internal val seamState: StateFlow<SeamState> get() = seam.state

    /** Channel views keyed by sub-id. Created on demand via [channel]. */
    private val channelViews = mutableMapOf<Short, Seam>()

    /**
     * Membership events carry a **bounded replay cache** (#692). A `replay = 0` flow drops
     * any [MembershipEvent] emitted while no one is collecting — and the room starts admitting
     * (emitting [MembershipEvent.Joined]) *before* a `host { onRoom }` consumer can subscribe,
     * so the join was lost into the void. The replay cache retains the most recent
     * [MEMBERSHIP_EVENT_REPLAY] events for a late subscriber, closing that startup race.
     *
     * Replay is **best-effort, not a membership log**: a subscriber to a long-lived room only
     * sees the recent tail, not the full history. [roster] remains the authoritative,
     * replay-safe source of current membership; treat [events] as idempotent notifications.
     */
    private val _events = MutableSharedFlow<MembershipEvent>(
        replay = MEMBERSHIP_EVENT_REPLAY,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: Flow<MembershipEvent> = _events.asSharedFlow()

    /**
     * A **zero-lag** view of the seam's availability, NOT a mirrored copy.
     *
     * A `MutableStateFlow` written by [localFabricLoop] would lag [Seam.capability] by one
     * collector dispatch, and the sites that read this level run on other coroutines — so a radio
     * death could be reported alongside a level still reading `Available`, the headline #1712 case
     * exactly inverted. Projecting the source directly makes every reader and the level agree by
     * construction.
     */
    override val localFabric: StateFlow<FabricAvailability> = MappedAvailability(seam.capability)

    /**
     * [Seam.capability]'s availability as read at **construction** — [localFabricLoop]'s seed.
     *
     * Captured here rather than at loop start so a drop landing in the construction → [start]
     * window still produces a [MembershipEvent.LocalFabricLost]: re-reading the seam at loop start
     * would find `Unavailable` already in place and mistake an unannounced transition for one that
     * had been reported.
     */
    private val constructionAvailability: FabricAvailability = seam.capability.value.availability

    /**
     * Emit a [MembershipEvent] on [events], logging it first (#1618 presence/partition diagnostics).
     *
     * Every membership transition this room announces — `Joined`/`Partitioned`/`WindowOpened`/
     * `Recovered`/`Left`/`HostLost`/… — flows through here, so a single off-device log stream names each
     * event with its peer id, reason, and (for `WindowOpened`) `expiresAt`, via the data-class
     * `toString()`. That is the artifact that makes an NW-mesh presence failure legible without
     * re-running the session: if the host never logs `Partitioned`/`WindowOpened` on a Wi-Fi drop, the
     * break is upstream (detector never started / heartbeat frames never routed), not in event fan-out.
     * Behaviour is unchanged — this is [MutableSharedFlow.tryEmit] with a preceding log.
     */
    private fun emitEvent(event: MembershipEvent) {
        logger.info { "room.event self=${selfId.value} role=${_role.value} $event" }
        _events.tryEmit(event)
    }

    /**
     * One-shot-per-sender latch (#1618): peers from which this room has already logged a first inbound
     * heartbeat frame. Keeps the every-5s ping/pong traffic out of the log while still proving, once,
     * that [seam] delivered a heartbeat frame stamped with that sender. Touched only under [lock].
     */
    private val heartbeatSendersSeen = mutableSetOf<PeerId>()

    // Deliberately its own number, not [memberInboxCapacity]: this buffers one shared stream for
    // whatever subscribers `incoming` has, while that one bounds a per-member hold. They were briefly
    // sized by a single public constant, which read as if turning the per-member hold off would also
    // shrink this — it does not, and `incoming` keeps its depth at `memberInboxCapacity = 0`.
    private val _incoming = MutableSharedFlow<RoomFrame>(extraBufferCapacity = INCOMING_BUFFER)
    override val incoming: Flow<RoomFrame> = _incoming.asSharedFlow()

    /**
     * Each admitted member's held frames, behind [incomingFrom] (#2802).
     *
     * Empty throughout on a room built with `memberInboxCapacity = 0`, which holds nothing and whose
     * [incomingFrom] refuses rather than hands back an empty stream.
     *
     * An entry is created in [addToRoster] and removed in [detachMember], each in the critical section
     * that changes [admittedById]. Routing is gated on [isAdmittedPeer], so no frame from a member can be
     * routed before its inbox exists; that pairing is the whole "held from admission" guarantee. A removed
     * inbox is [MemberInbox.close]d last: after [lock] is released, because closing can resume its
     * collector in place, and after the member has left the published [roster] and `Left` was emitted, so
     * a reader that sees its flow complete never still sees the member. [leave] closes and clears every entry
     * once the room is terminal, after releasing [lock] — but it emits no `Left` and leaves [roster] as it
     * was, so a reader completed by [leave] can still see its member on the roster. Guarded by [lock].
     */
    private val memberInboxes = HashMap<PeerId, MemberInbox>()

    /**
     * Broadcast bus for raw incoming [Swatch]es. [receive] fans every received
     * swatch here so per-peer [HeartbeatPartitionDetector] instances can subscribe
     * independently without contending for the [Seam.incoming] channel.
     *
     * Capacity 256 absorbs burst traffic before detectors are scheduled. Subscribers
     * that join after a frame is emitted will miss that frame; for heartbeat
     * liveness this is acceptable — the next heartbeat cycle catches up.
     */
    private val rawIncoming = MutableSharedFlow<Swatch>(extraBufferCapacity = 256)

    /**
     * Every channel frame this room should hand to a [RoomChannelSeam] — **both** the ones that
     * arrived directly and the ones the host relayed on a co-spoke's behalf.
     *
     * ## Why this is a second stream rather than more of [rawIncoming]
     *
     * [rawIncoming] would otherwise feed two consumers with different needs: [RoomChannelSeam.incoming],
     * which must see relayed channel frames, and [PerPeerSeam], which feeds each peer's
     * [HeartbeatPartitionDetector] — and that detector treats **any** inbound frame as proof of
     * liveness. Emitting a relayed payload into [rawIncoming] stamped with its origin would let A's
     * relayed *data* refresh B's detector for A.
     *
     * On a pure star that is inert (a joiner has no detector for an unroutable co-joiner), but the
     * send rule relays **everything** once the roster diverges — so on a partial-mesh, composite or
     * tiered topology where B does hold a direct edge to A, a dead A↔B link would be masked by
     * relayed traffic and never mature into [PartitionEvent.PeerUnresponsive]. That is the exact
     * inverse of the documented carve-out: **data is relayed; liveness is not** (#1592/#1576).
     *
     * ## Why the union is made here, by two producers, and never by `merge` (#2104)
     *
     * The obvious spelling of "a channel view sees both streams" is to hand the view
     * `merge(rawIncoming, relayedIncoming)`. It is wrong, and silently: `merge` subscribes to its
     * sources from child coroutines it **launches**, so a collector's subscription lands a dispatch
     * turn after its own coroutine first runs, whereas collecting a [SharedFlow] registers the slot
     * synchronously on first collect. Both streams are `replay = 0`, so every frame emitted inside
     * that widened window is dropped — and for a [us.tractat.kuilt.quilter.Quilter] that means its
     * first delta is lost and the peer converges only via the ~30 s anti-entropy backstop. #2026
     * shipped exactly that; #2104 is the report.
     *
     * Making the union at the **producers** removes the question rather than tightening the window:
     * this flow is live from field initialisation, so there is no subscription for a collector to
     * race. Keep it that way — do not reintroduce a combinator between this field and
     * [RoomChannelSeam], and keep that constructor parameter typed [SharedFlow] so the requirement
     * stays visible at the call site instead of living only in this paragraph.
     */
    private val channelIncoming = MutableSharedFlow<Swatch>(extraBufferCapacity = 256)

    /** The room's loops, made by [start] and cancelled by [leave]. Guarded by [lock]. */
    private var loopJobs: List<Job> = emptyList()

    /**
     * Each admitted peer's liveness detector and the job that runs it, keyed by [PeerId]. Guarded by
     * [lock]; written only by [startDetector], [stopDetector] and [leave].
     */
    private val detectors = mutableMapOf<PeerId, DetectorHandle>()

    private var closed = false
    private var hostLost = false

    /** **Joiner only.** The member that took this room's seat over, once the host said so. Guarded by [lock]. */
    private var supersededBy: PeerId? = null

    /**
     * **Joiner only.** Completed once this joiner is admitted (its own self-admission
     * [AdmitMessage.Welcome] arrives). The admit-deadline watcher awaits it: completion
     * means "admitted in time" and disarms the timeout; a completion that never comes
     * within [admitTimeout] fires [MembershipEvent.AdmissionFailed] ([AdmissionFailure.TimedOut]).
     * Never completed on a host (hosts don't wait to be admitted).
     */
    private val admitted = CompletableDeferred<Unit>()

    /**
     * **Joiner only.** Latches once the admit handshake has failed terminally
     * ([MembershipEvent.AdmissionFailed] emitted), so the two failure paths — a `Reject`
     * during initial join and the admit-deadline elapsing — emit exactly one event. Guarded by [lock].
     */
    private var admissionFailed = false

    /**
     * Latches once this room's [SeamReader] has failed and the room has claimed its ending for it
     * ([endBecauseReaderFailed]), so it ends once, and no other ending follows. Guarded by [lock].
     */
    private var readerFailed = false

    /**
     * **Joiner only.** The child job running the admit-deadline watcher ([watchAdmitDeadline]),
     * or null on a host / after teardown. Tracked so [leave] cancels it. The watcher itself
     * hands the actual failure off to a *detached* coroutine so [leave]'s cancellation of this
     * job can never cancel [failAdmission] (same discipline as the
     * [JoinerResumeMachine]'s reconnect job).
     */
    private var admitDeadlineJob: Job? = null

    /**
     * The host's [PeerId] as seen from a [SessionRole.Joiner].
     *
     * Identified when the joiner receives a [AdmitMessage.Welcome] whose
     * [AdmitMessage.Welcome.assignedPeerId] matches the swatch sender's PeerId —
     * the host's self-introduction. Null for hosts (hosts don't watch themselves).
     */
    private var hostPeerId: PeerId? = null

    // ── Key-proving exchange (#3211) ───────────────────────────────────────────

    /**
     * **Host only.** The challenges this host has sent and not yet seen answered, one per fabric
     * sender, each open for [admitTimeout]. Thread-safe on its own lock; [seatProvenJoiner] retires an entry
     * under [lock] as well, in the same critical section that admits, so a `Goodbye` (which drops the
     * entry under [lock]) lands either before the admission — and stops it — or after it.
     */
    private val pendingChallenges = PendingChallenges(clock)

    /**
     * **Joiner only.** The nonce of this joiner's latest `Hello`, which a challenge must echo to be
     * answered, and which a direct `Welcome` or a `Reject` must name ([AdmitMessage.Welcome.answers],
     * [AdmitMessage.Reject.answers]) for this joiner to act on it (#3215). The rest of an admission
     * burst names it too, and a burst frame naming another Hello is dropped (#3615). Null before the first
     * `Hello`, and from a reconnect episode's claim until its first Hello is minted
     * ([JoinerResumeHost.forgetLatestHello]), so an answer to the Hello before the episode cannot
     * close or end it. Guarded by [lock].
     */
    private var latestHelloNonce: ByteArray? = null

    /**
     * **Joiner only.** The membership id the host named on the direct `Welcome` that last admitted
     * this room ([AdmitMessage.Welcome.membership], #3215), or null before the first one. A `Welcome`
     * that answers a reconnect and names this id is the seat coming back; any other id is a fresh
     * admission, and replaces it. Guarded by [lock].
     */
    private var membership: String? = null

    /**
     * **Joiner only.** Every member a host `Welcome` has named since [latestHelloNonce] was minted
     * (#3615): the members the host vouches for in the admission that answers that Hello. A
     * reconnect's admission burst names every member the host holds, and a member admitted after the
     * host built the burst is named by its own roster `Welcome`, which can reach this room on its
     * fan-out lane before the burst does. Counting from the Hello rather than from the answer keeps
     * that member. A member leaves the count when it leaves the roster ([detachMember]), so the count
     * never holds more than the roster does between Hellos. Guarded by [lock].
     */
    private val namedSinceHello = mutableSetOf<PeerId>()

    /**
     * **Joiner only.** A reconnect closed and its admission burst is still arriving (#3615). The
     * host's own `Welcome` comes last in the burst; when the one naming the latest Hello arrives,
     * [rebuildRoster] drops every member the host has not named since that Hello. Cleared by that, or
     * by the next Hello. Guarded by [lock].
     */
    private var rosterRebuildPending = false

    /**
     * **Joiner only.** Each fabric sender whose challenge this joiner verified, and the challenge it
     * answered last from it, whose [Challenge.hostKey] is the key that sender proved. A `Welcome` is
     * accepted only from a sender here. Nothing taken after a `Welcome` is checked against this
     * record: a host intro, a roster entry and a pass, on the `Welcome` or renewed, are checked against
     * [welcomedChallenges], since before the first `Welcome` a challenge is anyone's to sign (#4123,
     * #4429, #4433). After it, only one naming the same host key and room is recorded here (#4427).
     * Guarded by [lock].
     *
     * The challenge is also the exchange the direct `Welcome` from that sender must be signed over
     * ([KeyAdmission.checkWelcome], personas Task 5.3), and it names the Hello it answered
     * ([Challenge.joinerNonce]), so a record left from an earlier Hello admits nothing under a later
     * one ([checkDirectWelcome]). One map, not a key map beside a challenge map, so the proven key and
     * the exchange cannot drift apart.
     *
     * Several senders can be here on a flat fabric: a co-joiner's stray challenge is answered too, since
     * it costs nothing, and proves only that the co-joiner holds some key. [hostPeerId] is still the
     * first sender here whose `Welcome` arrives.
     */
    private val answeredChallenges = mutableMapOf<PeerId, AnsweredChallenge>()

    /**
     * One answered [challenge], and whether a direct `Welcome` over it has been [welcomed] already:
     * an exchange admits once, so any later direct `Welcome` for it is refused before a byte of it is
     * decoded (personas Task 5.3). A record a Welcome admitted is never replaced by a challenge for
     * the same Hello ([answerChallenge]), so a replayed challenge cannot reset [welcomed]: single use
     * belongs to the Hello. Guarded by [lock], as the map holding it is.
     */
    private class AnsweredChallenge(val challenge: Challenge) {
        var welcomed: Boolean = false
    }

    /**
     * **Joiner only.** The persona each sender proved it acts as, in the signed direct `Welcome` that
     * admitted this joiner, when it acts as one ([KeyAdmission.checkWelcome]). The host's own roster
     * entry carries this, never the persona its intro names, which is unsigned. Guarded by [lock].
     */
    private val provenHostPersonas = mutableMapOf<PeerId, PersonaId>()

    /**
     * **Joiner only.** For each sender, the challenge of the exchange whose direct `Welcome` this
     * joiner last took from it ([checkDirectWelcome]): the host key and room every roster entry from
     * that sender is checked against ([checkRosterWelcome], #4123). Not [answeredChallenges]' record,
     * whose challenge no `Welcome` has yet closed. Only a `Welcome` that checked moves it.
     *
     * **Its host key and room id never change once set (#4427):** [answerChallenge] records no later
     * challenge from that sender naming another, and a `Welcome` is taken only over a recorded one. So
     * this is the room's pin of its host. What a later exchange does replace is the nonces and the host
     * persona, which the same key signed. Guarded by [lock].
     */
    private val welcomedChallenges = mutableMapOf<PeerId, Challenge>()

    /**
     * **Joiner only.** The roster entries taken from each sender before this joiner took any direct
     * `Welcome` from it, each with the challenge it was checked against then ([checkRosterWelcome]).
     * When that `Welcome` comes, every entry checked under another host key or room than its exchange
     * named is dropped ([refuteProvisionalEntries]): it was checked against a challenge anyone could
     * have signed, and the host's own exchange says it was not the host's. Emptied for a sender then.
     *
     * A record is written where its entry is added ([acceptWelcome]), never where a copy passes its
     * check: a copy that passes can still be dropped after, as a stale burst say, since `answers` is
     * unsigned, and a record it left would vouch for whatever entry came next under that id. So each
     * record is the check of an entry this room holds, and [detachMember] removes it with the entry:
     * the map is bounded by the roster. Guarded by [lock].
     */
    private val provisionalEntries = mutableMapOf<PeerId, MutableMap<PeerId, Challenge>>()

    // ── Reconnect / resume state ───────────────────────────────────────────────

    /**
     * **Host only.** Manages per-joiner reconnect windows.
     *
     * Null when this room's [role] is [SessionRole.Joiner] — the host doesn't
     * reconnect to itself, and the joiner doesn't manage windows for others.
     *
     * Constructed lazily at room start so the scope and clock are guaranteed ready.
     */
    private val reconnectController: JoinerReconnectController? =
        if (role == SessionRole.Host && constructedRoomId != null) {
            // Caller-supplied hold policy (#1614) if injected; else the standard fixed-window default.
            reconnectControllerFactory?.invoke(constructedRoomId, scope, clock)
                ?: DefaultJoinerReconnectController(
                    roomId = constructedRoomId,
                    // Honor the configured window rather than the controller's 60 s default, so the
                    // host-side window matches the joiner-side window (the JoinerResumeMachine's
                    // reconnect also budgets on heartbeatConfig.reconnectWindow) — symmetric by
                    // construction.
                    reconnectWindowMs = heartbeatConfig.reconnectWindow.inWholeMilliseconds,
                    clock = { clock().toEpochMilliseconds() },
                    scope = scope,
                )
        } else {
            null
        }

    /**
     * **Joiner only.** The reconnect state machine (#1122): owns the single-flight slot (#1280),
     * the reconnect guard, and
     * the auto-reconnect loop (#1037). Null when this room's [role] is [SessionRole.Host] —
     * the host doesn't resume against itself; its side of the protocol is
     * [reconnectController].
     *
     * The machine shares this room's [lock] (see the [lock] KDoc) and drives room-side
     * effects — detector silence/restore, reading the healed stream, membership events,
     * host-lost teardown — through the [JoinerResumeHost] callbacks below, each of which
     * takes the (reentrant) lock itself.
     */
    private val resumeMachine: JoinerResumeMachine? =
        if (role == SessionRole.Joiner) {
            JoinerResumeMachine(
                seam = seam,
                scope = scope,
                clock = clock,
                heartbeatConfig = heartbeatConfig,
                reweave = reweave,
                lock = lock,
                host = object : JoinerResumeHost {
                    override fun hostPeer(): PeerId? = lock.withLock { hostPeerId }

                    override fun isTerminal(): Boolean = lock.withLock { closed || hostLost || supersededBy != null }

                    override fun isClosed(): Boolean = lock.withLock { closed || supersededBy != null }

                    override fun prepareReHello(): ByteArray? = lock.withLock {
                        // Inherited obligation 4 (#3159, Task 1.7): the gate and the nonce in one
                        // critical section, so a room told it was superseded mints no Hello after.
                        if (closed || hostLost || supersededBy != null) return null
                        AdmitMessage.encode(newHello())
                    }

                    override fun forgetLatestHello() {
                        lock.withLock { latestHelloNonce = null }
                    }

                    override fun roomId(): String? = _roomId.value?.value

                    override fun silenceHostDetector(hostId: PeerId) {
                        lock.withLock { stopDetector(hostId) }
                    }

                    override fun restoreHostDetector(hostId: PeerId) {
                        lock.withLock { admittedById[hostId]?.let { startDetector(it) } }
                    }

                    // A third of the time an attempt waits for the host's answer: long enough that only a
                    // consumer that has stopped is given up on, and short enough to leave this same
                    // attempt, and the reconnect window, time to hear that answer.
                    override suspend fun <T> readingHealedStream(attempt: suspend () -> T): T =
                        reader.readingHealedStream(holdLimit = heartbeatConfig.resumeTimeout / 3, attempt)


                    override fun onReconnectStarted(hostId: PeerId, at: Instant, windowDeadline: Instant) {
                        // The level, not just the edge (#1723): without this the joiner's roster
                        // reported its host Connected while these two events said Partitioned, and a
                        // subscriber arriving after the edge could recover the state from neither
                        // surface. [hostId] is in [admittedById] on an admitted joiner — the same
                        // lookup [restoreHostDetector] does. Genuine lock acquisition, not a
                        // re-entry: JoinerResumeMachine.runReconnect calls this outside its own
                        // critical sections (the lock is reentrant either way).
                        val wasPartitioned = lock.withLock {
                            val existing = admittedById[hostId]?.liveness as? Liveness.Partitioned
                            updateMemberLiveness(
                                hostId,
                                Liveness.Partitioned(
                                    // First detection, preserved — see the [Liveness.Partitioned.since]
                                    // contract. Reachable double-detection, and the real-hardware
                                    // ordering: the radio dies (heartbeat Timeout → markPartitioned)
                                    // and only then does the socket notice (Torn → here). Overwriting
                                    // would drift `since` past the single Partitioned event a consumer
                                    // heard from the first detection.
                                    since = existing?.since ?: at,
                                    // The deadline, by contrast, genuinely MOVED: the resume machine's
                                    // withTimeoutOrNull budget runs from `at`, so [windowDeadline] is
                                    // the instant the seat is actually held to, and it is announced
                                    // immediately below — level and event cannot disagree.
                                    windowExpiresAt = windowDeadline,
                                ),
                            )
                            existing != null
                        }
                        // Idempotent like [markPartitioned]'s: the PARTITION is announced once, on the
                        // first detection. Without this gate the real-hardware Timeout-then-tear
                        // ordering emits Partitioned twice for one outage, so a consumer treating it as
                        // an edge — start a countdown, log a disconnect, bump a metric — double-counts.
                        // It is also what keeps [Liveness.Partitioned.since]'s contract literally true:
                        // `since` agrees with the single Partitioned event because there is only one.
                        if (!wasPartitioned) {
                            emitEvent(
                                MembershipEvent.Partitioned(
                                    hostId,
                                    at,
                                    ReconnectReason.TransportClosed,
                                    localFabric = localFabric.value,
                                ),
                            )
                        }
                        // WindowOpened stays UNCONDITIONAL — the deadline really did move on the tear,
                        // and a moved deadline must always be announced or a consumer counts down to a
                        // number it can no longer see is stale (the #1777 lesson, same reason as
                        // markPartitioned's).
                        emitEvent(MembershipEvent.WindowOpened(hostId, windowDeadline))
                    }

                    override fun claimHostLost(): Boolean = this@SeamRoom.claimHostLost()

                    override suspend fun onReconnectFailed(at: Instant, reason: FailureReason) =
                        announceHostLost(at, reason)
                },
            )
        } else {
            null
        }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    internal fun start() {
        // No fan-out writer is launched here any more (#2048): both queues are keyed by [PeerId], so
        // a lane and its writer are created together, under [lock], by the first enqueue for that
        // recipient ([admitLaneFor] / [relayLaneFor]). The #1781 ordering guarantee does not depend on
        // when a writer starts — the lane exists before the frame that created it is enqueued, and an
        // admit lane is unbounded, so anything queued before the writer is first dispatched is
        // drained, not lost.
        //
        // Lane writers are deliberately NOT in `loopJobs`: [leave] closes each lane rather than
        // cancelling its writer, so the loop completes on its own when the lane drains rather than
        // dying mid-item, and frames already enqueued may still be attempted before the seam tears —
        // exactly what the per-call `scope.launch`es this queue replaced did, since [leave] never
        // cancelled those either. (Only *may*: see the close site in [leave].) Otherwise they die
        // with [scope], or with their recipient — see [discardLanes].
        //
        // The loops are made LAZY and handed to [leave] under [lock] before the reader can tell this room
        // anything (#4340). A reader that has failed tells the room as it opens, and one on another thread
        // can fail at any moment after: either ends the room through [leave], which cancels what
        // [loopJobs] holds, and a cancelled lazy job never starts. A room that is closed already starts none.
        val jobs = buildList {
            add(scope.launch(start = CoroutineStart.LAZY) { runMainLoop() })
            add(scope.launch(start = CoroutineStart.LAZY) { runTornWatcher() })
            add(scope.launch(start = CoroutineStart.LAZY) { runDetectorRouteWatcher() })
            // Deliberately outside every role gate: self-reachability is a fact about this peer's
            // own end of the fabric, so a host needs it exactly as much as a joiner does.
            add(scope.launch(start = CoroutineStart.LAZY) { localFabricLoop() })
            if (reconnectController != null) {
                add(scope.launch(start = CoroutineStart.LAZY) { runReconnectEventLoop(reconnectController) })
            }
        }
        val alreadyClosed = lock.withLock {
            loopJobs = jobs
            closed
        }
        if (alreadyClosed) {
            jobs.forEach { it.cancel() }
            return
        }
        // Before anything is sent, and before [start] returns: the host's lobby sends `Commit` next, and a
        // joiner's main loop its Hello. What they invite must find this room open (#4331, #4334).
        reader.openRoom(onFailure = ::readerFailed, room = ::receive)
        jobs.forEach { it.start() }
    }

    // ── Local fabric: this peer's own reachability, as a level plus edges ──────

    /**
     * Fold [Seam.capability] into [localFabric]'s edges. Because [localFabric] projects the source
     * directly rather than mirroring it, the level is already current by the time an edge is emitted,
     * so it can never be *staler* than an edge. It can be **ahead** of one — events are buffered, so
     * under a rapid flap a consumer may read a newer level than the edge it is handling. See
     * [Room.localFabric] for the guarantee as consumers should rely on it (#1712).
     *
     * [Seam.capability] is a [StateFlow], not `incoming`, so collecting it here does not contend
     * with the ADR-034 single-collection contract.
     */
    private suspend fun localFabricLoop() {
        // Seeded from the value captured at CONSTRUCTION, not at loop start — see
        // constructionAvailability. `lastDecided` holds the last availability that *decided*
        // something (Available or Unavailable); Unknown never decides, so it seeds as null.
        var lastDecided: FabricAvailability? = constructionAvailability
            .takeIf { it !is FabricAvailability.Unknown }
        var previous: FabricAvailability = constructionAvailability
        seam.capability.collect { cap ->
            val next = cap.availability
            // The source conflates on the whole TransportCapability, so a role-only change can
            // re-deliver an unchanged availability. This is a FAST PATH, not a correctness guard:
            // review enumerated the fold's whole state space and `lastDecided` already suppresses
            // every duplicate edge on its own (Unavailable is gated on `lastDecided !is Unavailable`,
            // Available on `lastDecided is Unavailable`, Unknown decides nothing). Kept because it
            // states the intent at the point of delivery — but if you change the fold, `lastDecided`
            // is the invariant to preserve, and note that no test distinguishes this line's presence.
            if (next == previous) return@collect
            previous = next
            // No level write here — `localFabric` reads the source directly and is already current.
            when (next) {
                is FabricAvailability.Unavailable ->
                    if (lastDecided !is FabricAvailability.Unavailable) {
                        emitEvent(MembershipEvent.LocalFabricLost(clock(), next.reason))
                        lastDecided = next
                    }

                is FabricAvailability.Available -> {
                    if (lastDecided is FabricAvailability.Unavailable) {
                        emitEvent(MembershipEvent.LocalFabricRestored(clock()))
                    }
                    lastDecided = next
                }

                // Level only. lastDecided deliberately unchanged, so a recovery THROUGH Unknown
                // still restores.
                is FabricAvailability.Unknown -> Unit
            }
        }
    }

    // ── Torn watcher: react to permanent transport closure ────────────────────

    /**
     * Watches [Seam.state] for a [SeamState.Torn] transition and reacts **immediately**,
     * without waiting for heartbeat expiry — if the transport signals `Torn`, the session
     * layer trusts it directly.
     *
     * - **Host:** emits [MembershipEvent.Left] for each admitted peer (mirroring the
     *   heartbeat-based [LeaveReason.PartitionExpired] eviction path) and closes cleanly.
     * - **Joiner:** hands off to [JoinerResumeMachine.attemptReconnect], which either resumes
     *   over a re-woven base within the reconnect window or falls to terminal
     *   [MembershipEvent.HostLost].
     */
    private suspend fun runTornWatcher() {
        if (_role.value == SessionRole.Host) {
            seam.state.filterIsInstance<SeamState.Torn>().first()
            evictAllOnTear()
            leave(LeaveReason.Normal)
        } else {
            runJoinerTornWatcher()
        }
    }

    /**
     * **Joiner only.** On a transport `Torn`, trigger an in-window resume over a re-woven base
     * ([JoinerResumeMachine.attemptReconnect]) instead of going straight to terminal. Races the
     * heartbeat `TransportClosed` path in [handleUnresponsive]; the machine's reconnect guard
     * ensures only one wins.
     *
     * Single-shot — it fires only for the **first** tear. A subsequent in-session tear (after a
     * successful resume) is re-triggered by the host-liveness detector the machine restarts:
     * its `TransportClosed` funnels through [handleUnresponsive] into a fresh
     * [JoinerResumeMachine.attemptReconnect].
     */
    private suspend fun runJoinerTornWatcher() {
        seam.state.filterIsInstance<SeamState.Torn>().first()
        resumeMachine?.attemptReconnect(clock())
    }

    private fun evictAllOnTear() {
        val peerIds = lock.withLock { admittedById.keys.toList() }
        for (peerId in peerIds) {
            lock.withLock { stopDetector(peerId) }
            removeFromRoster(peerId, LeaveReason.Normal)
        }
    }

    // ── Reconnect event loop (host only) ─────────────────────────────────────

    /**
     * Collects [JoinerReconnectController] events and maps them to [MembershipEvent]s.
     *
     * - [JoinerReconnectEvent.WindowOpened] → [refineWindow], **not** an unconditional
     *   [MembershipEvent.WindowOpened]. [markPartitioned] already announced the window inline, so
     *   this is a refinement: it goes silent when the controller picked the same deadline — which
     *   [DefaultJoinerReconnectController] always does — and moves the level, announces, *and*
     *   re-fans the authoritative `Paused` when it did not. It used to be the *only* emitter, and
     *   that was the bug: the controller opens the window from a `scope.launch`, so its event reached
     *   this loop's `replay = 0` [kotlinx.coroutines.flow.SharedFlow] at an unpredictable later
     *   instant — discarded outright when this loop had not yet subscribed (#1618 Drop B) — and a
     *   joiner has no controller at all, so it never got a window (#1724).
     * - [JoinerReconnectEvent.Resumed] → logged and nothing more: every restore the controller is
     *   asked about comes from a Proof, which has already restored the seat and announced it in order
     *   with its Welcome burst (#3215).
     * - [JoinerReconnectEvent.WindowExpired] → [handleWindowExpired], which decides *once* whether
     *   this expiry is one to act on and, in the same section, back-stops the local eviction
     *   (#1618 Track C) and enqueues the authoritative [AdmitMessage.Farewell] (#1557). No extra
     *   *local* event is emitted here: the [MembershipEvent.Left] comes out of [detachMember],
     *   whether this arm or the [HeartbeatPartitionDetector]'s [PartitionEvent.PeerLost] gets there
     *   first.
     */
    private suspend fun runReconnectEventLoop(ctrl: JoinerReconnectController) {
        ctrl.events.collect { event ->
            when (event) {
                is JoinerReconnectEvent.WindowOpened ->
                    refineWindow(
                        event.peerId,
                        Instant.fromEpochMilliseconds(event.expiresAt),
                        WindowEpisode.Detected(event.detectedAt),
                    )
                // A Proof restored the seat and announced it in order with its Welcome burst
                // ([seatProvenJoiner]); this is the controller's echo of that restore (#3215).
                is JoinerReconnectEvent.Resumed ->
                    logger.debug { "room.controller.resumed peer=${event.peerId.value}: restored by its proof already" }
                is JoinerReconnectEvent.WindowExpired ->
                    handleWindowExpired(event)
            }
        }
    }

    // ── Main loop ──────────────────────────────────────────────────────────────

    /**
     * Sends [AdmitMessage.Hello] (joiner) once the fabric is [SeamState.Woven]. The room has been reading
     * since [start], so the host's answer finds it open.
     */
    private suspend fun runMainLoop() {
        if (_role.value == SessionRole.Joiner) {
            // Wait for the fabric to reach Woven before sending Hello.
            // Some transports (WebRTC, for one) hand back a Seam
            // before the underlying connection is established. Broadcasting Hello
            // while the fabric is still Weaving reaches no one, leaving the admit
            // handshake permanently stuck. SeamState.Woven is the fabric-agnostic
            // signal that the link is live and the broadcast will be carried.
            seam.state.first { it is SeamState.Woven }
            sendHello()
            // Arm the admit deadline (#1178): a dropped/refused Hello must fail loudly, not hang.
            lock.withLock { admitDeadlineJob = scope.launch { watchAdmitDeadline() } }
        }
    }

    /**
     * **Joiner only.** Waits up to [admitTimeout] for admission ([admitted]); if it never
     * completes, fails the room loudly with [AdmissionFailure.TimedOut].
     *
     * The failure is handed to a **detached** `scope.launch` rather than run inline: [failAdmission]
     * calls [leave], and [leave] cancels [admitDeadlineJob], the very coroutine this runs on. The room would
     * still end (#3043), but [leave] would then throw that cancellation and nothing after it would run (the
     * reconnect-job discipline of [JoinerResumeMachine]). Detaching makes the failure a sibling of this job,
     * immune to that cancellation.
     */
    private suspend fun watchAdmitDeadline() {
        val admittedInTime = withTimeoutOrNull(admitTimeout) { admitted.await() } != null
        if (!admittedInTime) {
            scope.launch { failAdmission(AdmissionFailure.TimedOut, clock()) }
        }
    }

    /**
     * **Joiner only.** Terminally fail the admit handshake: emit [MembershipEvent.AdmissionFailed]
     * (once) and tear the room down via [leave]. No-op if the room already went terminal or the
     * joiner was admitted after all (a late [admitted] completion or a stray post-admission `Reject`).
     * A room ending superseded ([claimSuperseded]) is terminal from the moment it is claimed, so an
     * admit deadline expiring before its `Left` is emitted adds nothing.
     *
     * Always invoked on a detached [scope] coroutine (see [watchAdmitDeadline] and the `Reject`
     * handler), so [leave] cancelling [admitDeadlineJob] never cancels this call.
     */
    private suspend fun failAdmission(reason: AdmissionFailure, at: Instant) {
        lock.withLock {
            if (closed || hostLost || admissionFailed || readerFailed || admitted.isCompleted || supersededBy != null) return
            admissionFailed = true
        }
        endingClaimedForTest?.invoke("admission-failed")
        emitEvent(MembershipEvent.AdmissionFailed(reason, at))
        leave(LeaveReason.Error("admission failed: $reason"))
    }

    /**
     * Take one frame [reader] read for this room: fan it to [rawIncoming] (for per-peer detectors) and
     * route it through the admit protocol / to [incoming].
     */
    private suspend fun receive(swatch: Swatch) {
        rawIncoming.emit(swatch)
        // Channel views collect [channelIncoming], never [rawIncoming] — this is the
        // direct half of the union that field's KDoc describes. Suspending `emit`, not
        // `tryEmit`: this path can back-pressure, and dropping a directly-delivered
        // frame here would be a strictly worse contract than the one it replaced.
        if (RoomChannel.isChannelFrame(swatch)) channelIncoming.emit(swatch)
        dispatchIncoming(swatch)
    }

    private suspend fun dispatchIncoming(swatch: Swatch) {
        val sender = swatch.sender ?: return
        val bytes = swatch.toByteArray()
        when {
            HeartbeatPartitionDetector.isHeartbeatFrame(bytes) -> {
                // Heartbeat frames are consumed by per-peer detectors via rawIncoming.
                // No further action needed here — the detector's incomingJob handles them.
                //
                // #1618 suspect 2 diagnostic: log the FIRST heartbeat frame seen from each sender (once
                // per sender — the every-5s ping/pong traffic stays out of the log). This fires at the
                // point BEFORE PerPeerSeam's `sender == targetPeerId` filter, so it proves the NwSeam
                // stamped this heartbeat frame with a concrete `sender` and delivered it to rawIncoming.
                // Read against detector.first-inbound: if the room logs a heartbeat frame from peer X here
                // but that peer's detector never logs first-inbound, the break is the PerPeerSeam filter /
                // sender mismatch; if this line never fires for X at all, NwSeam is not delivering X's
                // heartbeats to the room.
                val firstFromSender = lock.withLock {
                    if (heartbeatSendersSeen.add(sender)) detectors.containsKey(sender) else null
                }
                if (firstFromSender != null) {
                    val kind = when {
                        bytes.decodeToString().startsWith(HeartbeatPartitionDetector.PONG_PREFIX) -> "pong"
                        else -> "ping"
                    }
                    logger.debug {
                        "room.heartbeat.first-from sender=${sender.value} self=${selfId.value} " +
                            "kind=$kind hasDetector=$firstFromSender"
                    }
                }
            }
            AdmitMessage.isAdmitFrame(bytes) -> handleAdmitFrame(sender, bytes)
            RoomChannel.isChannelFrame(bytes) -> {
                // Channel frames are routed to [RoomChannelSeam] subscribers via rawIncoming.
                // Admit gating is applied per-subscriber in [RoomChannelSeam.incoming].
                // No additional routing needed here.
            }
            LobbyMessage.isLobbyFrame(bytes) -> {
                // A freeze-round tail frame that crossed the adopt boundary (#1439): on a mesh with no
                // total delivery order, a peer's broadcast FreezeAck (or a late Reopen) can arrive after
                // this peer received Commit and adopted. Drop it — without this it would fall through to
                // [routeApplicationFrame] and surface as a bogus application [RoomFrame]. On a host
                // whose `Commit` is still going out the lobby is given it too.
            }
            // Fires BEFORE the `isAdmittedPeer` arm below, so it inherits none of that arm's
            // gating — which is precisely why [handleRelayFrame] carries its own admission check.
            // This is the "an earlier guard un-pins an older test" shape; the two guards are
            // mutated in combination, not separately.
            RelayEnvelope.isRelayFrame(bytes) -> handleRelayFrame(sender, bytes)
            isAdmittedPeer(sender) -> routeApplicationFrame(sender, bytes)
            else -> { /* drop: application frame from unadmitted peer */ }
        }
    }

    // ── Admit protocol ────────────────────────────────────────────────────────

    /**
     * Decode one admit frame and handle it. A frame whose data does not convert decodes to `null` and
     * is refused alone (#4436). Nothing here catches what a handler throws: that ends the room.
     */
    private suspend fun handleAdmitFrame(sender: PeerId, bytes: ByteArray) {
        when (val msg = AdmitMessage.decode(bytes)) {
            is AdmitMessage.Hello -> {
                if (_role.value == SessionRole.Host) {
                    val target = msg.targetRoom
                    val keyed = msg.keyed()
                    // Protocol-version gate (#1569, tightened for #1994). A joiner declaring a
                    // version outside this build's supported range is refused at admit time with a
                    // terminal ProtocolMismatch — better than completing the handshake and failing
                    // later on a frame neither side can decode. Since v2 a version-LESS Hello is
                    // refused too: no declared version means the peer predates #1569 and therefore
                    // cannot relay, which is exactly the population the bump excludes. See
                    // ProtocolVersion's KDoc, including why a pre-#1569 HOST is undefendable.
                    if (!ProtocolVersion.isSupported(msg.protocolVersion)) {
                        logger.debug {
                            "Rejecting Hello from $sender: protocol-mismatch (${msg.protocolVersion})"
                        }
                        scope.launch {
                            val rejectBytes = AdmitMessage.encode(
                                AdmitMessage.Reject(
                                    "protocol-mismatch: ${msg.protocolVersion} not in " +
                                        "${ProtocolVersion.MIN_SUPPORTED}..${ProtocolVersion.MAX_SUPPORTED}",
                                    RejectCode.ProtocolMismatch,
                                    answers = msg.joinerNonce,
                                ),
                            )
                            runCatchingCancellable { seam.sendTo(sender, rejectBytes) }
                        }
                    } else if (keyed == null) {
                        // The v3 half of the same gate (#3210). The key and nonce are optional on
                        // the wire only so that a v2 Hello still decodes and reaches the version
                        // check above; a Hello that declares v3 carries both, or it does not speak
                        // the version it declares.
                        logger.debug { "Rejecting Hello from $sender: protocol-mismatch (v3 hello without a key or nonce)" }
                        scope.launch {
                            val rejectBytes = AdmitMessage.encode(
                                AdmitMessage.Reject(
                                    "protocol-mismatch: a v${msg.protocolVersion} hello names a device key and a joiner nonce",
                                    RejectCode.ProtocolMismatch,
                                    answers = msg.joinerNonce,
                                ),
                            )
                            runCatchingCancellable { seam.sendTo(sender, rejectBytes) }
                        }
                    } else if (KeyAdmission.challengeForm(msg, roomKey) == null) {
                        // A Hello's target is echoed inside the signed challenge (F4, personas
                        // Task 5.2), and a target with no UTF-8 or more than 65 534 bytes of it cannot
                        // be. No room key is that long, so it names no room this host serves.
                        logger.debug { "Rejecting Hello from $sender: room-mismatch (a target this host cannot echo)" }
                        scope.launch {
                            val rejectBytes = AdmitMessage.encode(
                                AdmitMessage.Reject("room-mismatch: a target this host cannot echo", RejectCode.RoomMismatch, answers = keyed.joinerNonce),
                            )
                            runCatchingCancellable { seam.sendTo(sender, rejectBytes) }
                        }
                    } else if (target != null && roomKey != null && target != roomKey) {
                        // Room-bound admission gate (A2, #1172). Reject only a *positive*
                        // mismatch — both sides name a room and they differ. A null target
                        // (transport already bound the room) or a host without a declared
                        // room key stays permissive, preserving existing single-room fabrics —
                        // but a host without one signs no target into its challenge, so a
                        // current joiner that named one refuses it (F4, #4086). Neither key is
                        // written anywhere: on kuilt-nw a room key is the TLS bearer secret (#4122).
                        logger.debug { "Rejecting Hello from $sender: room-mismatch (the target is not this room's key)" }
                        scope.launch {
                            val rejectBytes = AdmitMessage.encode(
                                AdmitMessage.Reject(
                                    "room-mismatch: the target is not this room's key",
                                    RejectCode.RoomMismatch,
                                    answers = keyed.joinerNonce,
                                ),
                            )
                            runCatchingCancellable { seam.sendTo(sender, rejectBytes) }
                        }
                    } else {
                        val successor = lock.withLock { seatedSuccessorFor(sender, keyed.key) }
                        if (successor != null) {
                            // A superseded process saying Hello again, usually its reconnect after a
                            // link that was dead when Decided 19's direct Farewell went (#3159, Task
                            // 1.7), or a new process of the device reusing the old id. Tell it rather
                            // than challenge it: admitted, it would take an additional seat of its key
                            // and the superseded membership would be back. A Reject naming its Hello,
                            // not a Farewell, so a process that has no host yet hears it too (Decided 32).
                            logger.info { "room.hello.superseded peer=${sender.value} by=${successor.value}" }
                            scope.launch {
                                val reject = AdmitMessage.Reject.superseded(successor.value, keyed.joinerNonce)
                                runCatchingCancellable { seam.sendTo(sender, AdmitMessage.encode(reject)) }
                            }
                        } else {
                            challengeJoiner(sender, keyed)
                        }
                    }
                }
            }
            is AdmitMessage.Challenge -> {
                if (_role.value == SessionRole.Joiner) {
                    scope.launch { answerChallenge(sender, msg) }
                }
            }
            is AdmitMessage.Proof -> {
                if (_role.value == SessionRole.Host) {
                    // Taken here, in frame order, and only checked on the launched coroutine: a proof
                    // always answers the challenge that was current when it arrived. Taken inside the
                    // launch, a proof delayed past its sender's Goodbye and next Hello would take
                    // that newer challenge and, failing its nonce, refuse the joiner's honest answer.
                    //
                    // A proof for an older challenge (#3159, Task 1.7) — the sender said Hello again, or a
                    // stale Hello on another path replaced the challenge it answers — leaves the current
                    // one untaken and is dropped here, never refused: see [PendingChallenges.take]. Its
                    // nonce is read without the signature, which is checked only against a match.
                    val answering = AdmissionProof.decode(msg.statement)?.hostNonce
                    val pending = pendingChallenges.take(sender, answering)
                    if (pending == null) {
                        logger.debug { "room.proof.dropped peer=${sender.value}: no open challenge it answers" }
                    } else {
                        scope.launch { handleProof(sender, msg, pending) }
                    }
                }
            }
            is AdmitMessage.Welcome -> {
                // Checked here, in frame order, and inline: the signed Welcome suspends to verify, and
                // the rest of its burst — the member Welcomes, the host's intro — and anything after it
                // must not overtake it (personas Task 5.3).
                if (_role.value == SessionRole.Joiner && checkDirectWelcome(sender, msg)) {
                    val check = checkRosterWelcome(sender, msg)
                    if (check is RosterCheck.Passed) handleWelcome(sender, msg, check.provisionalUnder)
                }
            }
            is AdmitMessage.Goodbye -> {
                if (_role.value == SessionRole.Host) {
                    // Under the room lock, so it orders against [settleSeat]'s retire-and-admit: a
                    // Goodbye between a Challenge and its Proof leaves nothing to admit (#3211).
                    //
                    // The Farewell is enqueued in the section that removes the member (#3628), as
                    // every `Paused`/`Unpaused` and the roster `Welcome` are (#3625, #3630). Enqueued
                    // after it, an exchange that spent this member's window could decide in the gap,
                    // find the seat gone and enqueue its expired Farewell first ([settleSpentWindow]),
                    // and every bystander would read this clean leave as `PartitionExpired`. It goes
                    // before the removal so the `Left` the removal emits, and any consumer code that
                    // runs inline on it, comes after it too. The fan-out leaves out the sender either way.
                    lock.withLock {
                        pendingChallenges.drop(sender)
                        stopDetector(sender)
                        propagateFarewell(sender)
                        detachMember(sender, LeaveReason.Normal)
                    }?.close()
                }
            }
            is AdmitMessage.Farewell -> {
                if (_role.value == SessionRole.Joiner) {
                    handleFarewell(sender, msg)
                }
            }
            is AdmitMessage.Paused -> {
                if (_role.value == SessionRole.Joiner) {
                    handlePaused(sender, msg)
                }
            }
            is AdmitMessage.Unpaused -> {
                if (_role.value == SessionRole.Joiner) {
                    handleUnpaused(sender, msg)
                }
            }
            is AdmitMessage.Reject -> {
                if (_role.value == SessionRole.Joiner) handleReject(sender, msg)
            }
            is AdmitMessage.GrantRenewal -> {
                if (_role.value == SessionRole.Joiner) handleGrantRenewal(sender, msg)
            }
            // Malformed, or naming a value its type refuses, such as a blank room id (#4432): dropped,
            // and the frame loop goes on.
            null -> logger.info { "room.admit.undecodable from=${sender.value}: dropped" }
        }
    }

    /**
     * **Host only.** Seat a joiner that has just proved its device key: consult the key → seat table
     * and act on it (#3159, Task 1.5).
     *
     * [keyed] is the Hello the gate let through, whose joiner has since proved [KeyedHello.key]
     * ([handleProof]); [generation] is the pending challenge that proof answered.
     *
     * The table is read under [lock] **at Proof time**, never at Challenge time, because a `Goodbye`
     * or a window expiry can land between the two. What [decideSeat] answers:
     * - [SeatDecision.Restore] on a **connected** seat: the same membership, restored without asking
     *   the window controller, which would answer `WindowNotYetOpen` for a window never opened.
     * - [SeatDecision.Restore] on a **partitioned** seat: the controller is asked, outside the lock,
     *   through a [ProvenResume] — built here, after the key check, which is the only place the Proof
     *   path builds one. `Success` restores the seat. `WindowNotYetOpen` means the window has not
     *   opened yet, not that it closed: the seat is still held, and it is restored as a connected one
     *   would be. Any other verdict means the seat is gone: it is released, and the key is decided
     *   again without it (Decided 23).
     * - [SeatDecision.RestoreUnderNewId]: the key's partitioned seat, under another id, is taken over
     *   once the controller is asked about it ([settleRestoreUnderNewId], #3213). The old member
     *   leaves with [LeaveReason.Superseded], the joiner joins with its identity and key, the other
     *   members are sent `Farewell(old, supersededBy = new)` and then the new member's roster
     *   Welcome, and the old member is sent the same `Farewell` directly (Decided 19), so a room
     *   still running there ends instead of saying Hello again. A refusal releases the seat as above.
     * - [SeatDecision.KeyConflict]: a terminal `Reject`.
     * - [SeatDecision.ReleaseAndAdmit]: the claimed id's seat — partitioned under another key, or
     *   revoked under this one — is given up, and the joiner is admitted as the re-decision says
     *   (Decided 14, 18, 30). When that re-decision is a newcomer, the policy is asked **first**, with
     *   the seat still held, and the seat is released only for its `Admit` ([settleRelease]): a
     *   newcomer the policy does not admit evicts nobody.
     * - a [SeatDecision.Newcomer] — [SeatDecision.Ordinary], or [SeatDecision.AdditionalSeat] for
     *   another tab of a device whose seats are all connected (Decided 30) — is asked about: the host's
     *   [AdmissionPolicy] decides it outside the lock ([askPolicy]), and the next pass decides again
     *   and acts on its answer if the verdict is still a newcomer: [admitNewMember] with the terms it
     *   gave, or a `Reject` with its code (#3220). The policy is asked at most once per exchange.
     * - [SeatDecision.Returning] — the seat is gone and [pass] is good — admits a new member without
     *   asking, marked as the same device returning ([admitReturning], #3222). [pass] is checked once,
     *   when the Proof is ([returnPass]), and its revocation and end again in every pass that decides. It
     *   is a pass the joiner presented, or the last one this host signed its key (Decided 34, #3745).
     *
     * **Revocation is checked once per key, before any restore verdict is trusted** (Decided 14,
     * [decideUnderRevocation]). A seat of the proven key admitted before the key's revocation cutoff is
     * never restored: the claimed id's own is released and the key decided again, and any other is left
     * out of the decision, so it cannot come back as [SeatDecision.RestoreUnderNewId].
     *
     * A restore sends the joiner the Welcome burst with its direct Welcome marked
     * [ReturnKind.Restored] and naming the membership id the seat already had. It emits
     * [MembershipEvent.Resumed] only when it ends a partition: once per partition, and never for a
     * connected seat (#3215). It tells the other members nothing new, except the `Unpaused` that ends
     * a partitioned seat's hold. A release is a [LeaveReason.PartitionExpired]
     * `Left` and an expired `Farewell` to the others, ahead of the new member's `Joined` and roster
     * Welcome on the same lanes.
     *
     * **Every decision is acted on in the critical section that took it** ([settleSeat]); only what
     * cannot run under [lock] — asking the controller, closing an inbox, sending — runs between
     * passes, and the next pass decides again from the seats as they are then. A release removes the
     * seat in the same section that chose to, so a heartbeat that heals the seat a moment later finds
     * nothing to heal, and one that healed it a moment earlier is seen by the decision (Decided 18,
     * 30). A challenge no longer current (a `Goodbye`, a newer `Hello` from the same sender, its
     * deadline) seats nobody.
     *
     * **A window `Success` is acted on in the next pass, or its seat is ended there**
     * ([settleSpentWindow]). The answer spends the window and stops its timer, so nothing else will
     * ever end that seat: no expiry fans its `Farewell` out, and a later ask is refused. If the pass
     * neither takes the seat over nor restores it — the challenge went stale, or the seat was lost or
     * healed meanwhile — a seat still held in that episode is released, and one already gone has its
     * expired `Farewell` sent to the other members, so no star bystander is left holding it (#1557).
     *
     * **One exchange asks about a seat at a time** ([windowClaims]); another waits until that one has
     * acted on its answer, then decides again.
     *
     * The loop ends: a release leaves the claimed id holding no seat, so it releases at most once, the
     * controller is asked again only about a partition episode it was not asked about before, and a
     * wait ends when another exchange's pass does.
     */
    private suspend fun seatProvenJoiner(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        standing: PersonaStanding,
        generation: Long,
        deadline: Instant,
        pass: ReturnPass?,
        helloPrincipal: Principal?,
        signing: WelcomeSigning,
    ) {
        val exchange = SeatExchange()
        try {
            seatProvenJoiner(joinerPeerId, keyed, standing, generation, deadline, pass, helloPrincipal, signing, exchange)
        } finally {
            // Every pass that does not ask releases the claim already; this covers a throw, a
            // cancellation, and the controller's own failure.
            lock.withLock { releaseWindowClaim(exchange) }
        }
    }

    /**
     * **Test-visibility.** Run in [seatProvenJoiner] once [settleSeat]'s critical section has decided
     * a pass and before the exchange acts on it, given the outcome's class name. It is the gap a
     * thread can stall in between a decision and the controller call that reports it (#3675), and a
     * test suspends here to stand in for that stall. Null in production.
     */
    @Volatile
    internal var seatSettledForTest: (suspend (outcome: String) -> Unit)? = null

    private suspend fun seatProvenJoiner(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        judged: PersonaStanding,
        generation: Long,
        deadline: Instant,
        pass: ReturnPass?,
        helloPrincipal: Principal?,
        signing: WelcomeSigning,
        exchange: SeatExchange,
    ) {
        var asked: AskedWindow? = null
        var released: PeerId? = null
        var vetted: AdmissionDecision? = null
        var standing = judged
        while (true) {
            val seating = settleSeat(joinerPeerId, keyed, standing, generation, pass, helloPrincipal, asked, released, vetted, exchange)
            seatSettledForTest?.invoke(seating::class.simpleName.orEmpty())
            when (seating) {
                SeatOutcome.Stale -> return logStaleAdmission(joinerPeerId)
                // Outside the lock: a judgement checks signatures. The answers this exchange holds are
                // about its key and its seats, which a persona's statements do not change, so they stand.
                is SeatOutcome.Rejudge -> {
                    val before = standing.basis
                    standing = rejudge(joinerPeerId, seating.standing)
                    // The policy answered about a joiner let in on [before]. It is not that joiner now,
                    // so an answer it gave says nothing about this one, and it is asked again (#4261).
                    if (standing.basis != before) vetted = null
                }
                // Outside the lock: it writes the cache, which may be durable.
                is SeatOutcome.Pin -> standing = pinPerson(joinerPeerId, seating.standing, seating.delegation)
                is SeatOutcome.Vet -> when (val answer = askPolicy(joinerPeerId, seating.request, deadline)) {
                    is PolicyAnswer.Decided -> vetted = answer.decision
                    // The challenge ran out while the policy decided: nothing is owed, and the joiner's
                    // own admit deadline ends the attempt. A later Hello is asked about afresh.
                    PolicyAnswer.TimedOut -> return
                    PolicyAnswer.Failed -> return refuseOnHelloLink(
                        joinerPeerId,
                        keyed,
                        generation,
                        helloPrincipal,
                        "admission-policy-failed: the host's admission policy failed",
                        RejectCode.AdmissionPolicyFailed,
                    )
                }
                is SeatOutcome.AwaitWindow -> {
                    logger.debug { "room.admit.await-window peer=${joinerPeerId.value} seat=${seating.seat.value}" }
                    // This exchange has moved on from the seat its answer was about, and released its
                    // claim on that seat, so another exchange may end the seat while this one waits.
                    // An answer about it must never be acted on after that.
                    if (asked?.peerId != seating.seat) asked = null
                    seating.released.await()
                }
                is SeatOutcome.SpentWindowSettled -> {
                    seating.detached?.close()
                    if (seating.detached != null) released = seating.seat
                    asked = null
                }
                is SeatOutcome.AskWindow -> {
                    // As for a wait: an answer about a seat this exchange has moved on from is dropped.
                    if (asked?.peerId != seating.peerId) asked = null
                    val answer = askWindow(seating.peerId, keyed.key)
                    if (answer == WindowAnswer.Failed) {
                        return refuseOnHelloLink(
                            joinerPeerId,
                            keyed,
                            generation,
                            helloPrincipal,
                            "host-failed: the host could not consult its reconnect window",
                            RejectCode.HostFailed,
                        )
                    }
                    asked = AskedWindow(seating.peerId, seating.episode, answer)
                }
                is SeatOutcome.Released -> {
                    seating.detached.close()
                    // Its window is disarmed, since its expiry has nothing left to evict.
                    // At the instant the release was decided, not now (#3675): a thread stalled here
                    // past this id's next drop would otherwise disarm that newer window.
                    reconnectController?.onPeerRecovered(seating.peerId, seating.decidedAtMs)
                    released = seating.peerId
                    asked = null
                }
                is SeatOutcome.Refused -> {
                    runCatchingCancellable { seam.sendTo(joinerPeerId, AdmitMessage.encode(seating.reject)) }
                    return
                }
                is SeatOutcome.Restored -> {
                    // Its `Unpaused` was enqueued in the section that restored the seat ([restoreSeat]).
                    if (seating.endedPause) {
                        // The window this partition opened, or is about to open, is not needed any
                        // more. A window `Success` spent needs nothing.
                        if (!asked.spent(joinerPeerId)) {
                            reconnectController?.onPeerRecovered(joinerPeerId, seating.decidedAtMs)
                        }
                    }
                    seating.burst?.let { sendAdmissionBurst(it, keyed.joinerNonce, ReturnKind.Restored, signing, freshSeat = false) }
                    rememberAdmitted(joinerPeerId, standing)
                    return
                }
                is SeatOutcome.Admitted -> {
                    sendAdmissionBurst(seating.burst, keyed.joinerNonce, returnKind = null, signing, freshSeat = true)
                    rememberAdmitted(joinerPeerId, standing)
                    return
                }
                is SeatOutcome.Superseded -> {
                    seating.detached.close()
                    // A window `Success` is spent; any other answer left it to open, or open already,
                    // over a seat that is gone, and its expiry would only re-announce the departure.
                    if (!asked.spent(seating.previous)) {
                        reconnectController?.onPeerRecovered(seating.previous, seating.decidedAtMs)
                    }
                    sendAdmissionBurst(seating.burst, keyed.joinerNonce, ReturnKind.Restored, signing, freshSeat = true)
                    // Decided 19: told directly, since the other members' fan-out excludes its subject.
                    // Last, and best-effort: its link is the one that went quiet, and a send into it
                    // must not hold the new member's Welcomes back.
                    val farewell = AdmitMessage.Farewell(seating.previous.value, supersededBy = joinerPeerId.value)
                    runCatchingCancellable { seam.sendTo(seating.previous, AdmitMessage.encode(farewell)) }
                        .onFailure { logger.debug { "room.supersede.farewell-unsent peer=${seating.previous.value}: $it" } }
                    rememberAdmitted(joinerPeerId, standing)
                    return
                }
            }
        }
    }

    private fun logStaleAdmission(joinerPeerId: PeerId) {
        logger.debug { "room.admit.stale peer=${joinerPeerId.value}: its challenge is no longer current" }
    }

    /** What the window controller said about a partitioned seat a proof asked to restore. */
    private enum class WindowAnswer {
        /** The window was open, and is spent on this restore. */
        Restored,

        /** No window has opened yet: the seat is held, and the controller is merely behind. */
        NotYetOpen,

        /** The window refused: the seat is gone, if the refusal is about this partition episode. */
        Refused,

        /** The controller threw. */
        Failed,
    }

    /** The controller's [answer] about [peerId]'s seat, in its partition episode [episode]. */
    private class AskedWindow(val peerId: PeerId, val episode: Long, val answer: WindowAnswer)

    /** Whether this answer spent [peerId]'s window: a `Success` about that seat. */
    private fun AskedWindow?.spent(peerId: PeerId): Boolean = this?.peerId == peerId && answer == WindowAnswer.Restored

    /**
     * Ask the window controller to restore [peerId]'s partitioned seat for a joiner that proved [key].
     * The controller may be the consumer's own hold policy (#1614), so it is asked outside [lock], and
     * a throw is caught here: on Kotlin/Native an escape from this launched coroutine aborts the
     * process. The [ProvenResume] names this room's own id, so the controller's own room check can
     * never refuse it; the proof already named this room ([KeyAdmission.checkProof]).
     */
    private suspend fun askWindow(peerId: PeerId, key: DidKey): WindowAnswer {
        // Only a host holds seats, and a host always has both.
        val ctrl = checkNotNull(reconnectController) { "only a host restores a seat, and a host has a reconnect controller" }
        val roomId = checkNotNull(constructedRoomId) { "only a host restores a seat" }
        val verdict = try {
            ctrl.tryResume(ProvenResume(peerId, roomId, key), at = clock().toEpochMilliseconds())
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.restore.window-failed peer=${peerId.value}" }
            null
        }
        val answer = when (verdict) {
            ResumeResult.Success -> WindowAnswer.Restored
            ResumeResult.WindowNotYetOpen -> WindowAnswer.NotYetOpen
            ResumeResult.WindowClosed -> WindowAnswer.Refused
            null -> WindowAnswer.Failed
        }
        return answer
    }

    /** What the host's [AdmissionPolicy] said about one newcomer, or why it said nothing. */
    private sealed interface PolicyAnswer {
        class Decided(val decision: AdmissionDecision) : PolicyAnswer

        /** The newcomer's challenge ran out first: the decision was cancelled. */
        data object TimedOut : PolicyAnswer

        /** The policy threw. */
        data object Failed : PolicyAnswer
    }

    /**
     * Ask the host's [AdmissionPolicy] about [request] (#3220), outside [lock], bounded by the
     * newcomer's challenge [deadline] (census P7): unbounded, a stalled policy would park one
     * coroutine per verified Proof for the room's life, and anyone can send those.
     *
     * The policy is the app's own code, so a throw is caught here: on Kotlin/Native an escape from
     * this launched coroutine aborts the process. `ensureActive` tells this coroutine's own
     * cancellation, which propagates, from one the policy minted — its own `withTimeout`, say — which is
     * a failure like any other throw (#1834). The bound's own expiry is not a throw:
     * `withTimeoutOrNull` answers null for it alone.
     */
    private suspend fun askPolicy(joinerPeerId: PeerId, request: AdmissionRequest, deadline: Instant): PolicyAnswer {
        val policy = checkNotNull(admission) { "only a host asks its policy" }.policy
        val decision = try {
            withTimeoutOrNull(deadline - clock()) { policy.decide(request) }
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.admit.policy-failed peer=${joinerPeerId.value}" }
            return PolicyAnswer.Failed
        }
        if (decision == null) {
            logger.info { "room.admit.policy-timed-out peer=${joinerPeerId.value}: the challenge ran out while the policy decided" }
            return PolicyAnswer.TimedOut
        }
        return PolicyAnswer.Decided(decision)
    }

    /** What [settleSeat] decided, for [seatProvenJoiner] to act on outside [lock]. */
    private sealed interface SeatOutcome {
        /** The challenge is no longer current: seat nobody. */
        data object Stale : SeatOutcome

        /**
         * What [standing] was judged against has changed since: a merge replaced the persona cache's
         * entry for its persona, or its delegation no longer [stands][DelegationJudgement.stands]. Judge
         * it again ([rejudge]), then decide again.
         */
        class Rejudge(val standing: PersonaStanding.Proven) : SeatOutcome

        /**
         * The next pass would seat the joiner on [delegation], whose person the host has not pinned yet.
         * Pin them ([pinPerson]), then decide again.
         */
        class Pin(val standing: PersonaStanding.Proven, val delegation: DelegationStanding) : SeatOutcome

        /**
         * Ask the window controller about [peerId]'s partitioned seat in its partition [episode], then
         * decide again. [peerId] is the claimed id for a same-id restore, and the seat being taken
         * over for a restore under a new id.
         */
        class AskWindow(val peerId: PeerId, val episode: Long) : SeatOutcome

        /**
         * [peerId]'s held seat was released, and the other members' `Farewell` enqueued, in the deciding
         * critical section: close its inbox, then decide again. [decidedAtMs] is the instant that
         * section decided, which the recovery the controller is told of names.
         */
        class Released(val peerId: PeerId, val detached: DetachedMember, val decidedAtMs: Long) : SeatOutcome

        /**
         * Refuse the joiner with [reject] and seat nobody: a key conflict, or an id superseded under
         * the key it proved ([toldSuperseded]).
         */
        class Refused(val reject: AdmitMessage.Reject) : SeatOutcome

        /**
         * The held seat came back. [endedPause]: the seat was partitioned until now. [burst] is null
         * when the challenge stopped being current, so a newer exchange owes the joiner its Welcomes.
         * [decidedAtMs]: as for [Released].
         */
        class Restored(val burst: AdmissionBurst?, val endedPause: Boolean, val decidedAtMs: Long) : SeatOutcome

        /** A new member was added. */
        class Admitted(val burst: AdmissionBurst) : SeatOutcome

        /** Ask the host's policy about [request], then decide again: a [SeatDecision.Newcomer]. */
        class Vet(val request: AdmissionRequest) : SeatOutcome

        /**
         * [previous]'s partitioned seat was taken over by the joiner under its new id, in the deciding
         * critical section: [previous] left, its `Farewell` was enqueued to the other members, and the
         * joiner was added as [burst]'s member. Close [detached], send the burst, and tell [previous].
         * [decidedAtMs]: as for [Released].
         */
        class Superseded(val previous: PeerId, val detached: DetachedMember, val burst: AdmissionBurst, val decidedAtMs: Long) : SeatOutcome

        /**
         * Another exchange is asking the controller about [seat] ([windowClaims]): wait for [released],
         * then decide again.
         */
        class AwaitWindow(val seat: PeerId, val released: CompletableDeferred<Unit>) : SeatOutcome

        /**
         * A window `Success` spent on [seat] that this pass did not act on was settled in the deciding
         * critical section ([settleSpentWindow]): the seat was released ([detached] non-null) or, gone
         * already, its expired `Farewell` was enqueued to the other members. Close [detached], forget
         * the answer, and decide again.
         */
        class SpentWindowSettled(val seat: PeerId, val detached: DetachedMember?) : SeatOutcome
    }

    /** One run of [seatProvenJoiner], the identity its [WindowClaim] is held under. */
    private class SeatExchange {
        /** The seat this exchange holds the [windowClaims] claim on, if any. Guarded by [lock]. */
        var claimed: PeerId? = null
    }

    /** [exchange]'s claim on asking about one seat; [released] completes once it has acted on the answer. */
    private class WindowClaim(val exchange: SeatExchange) {
        val released = CompletableDeferred<Unit>()
    }

    /**
     * What a joiner is sent once it is seated: its [member] entry, the members it did not know
     * ([existing]), and the membership it holds ([memberships], #3215): its id, and the admission
     * instant and terms its pass is issued on (#3221).
     */
    private class AdmissionBurst(val member: Member, val existing: List<Member>, val membership: Membership, val returning: ReturningMark? = null)

    /**
     * **Host only; the critical section of [seatProvenJoiner].** Decide against the seats as they are
     * now and act on the decision, all under one acquisition of [lock]: retire the challenge and
     * change the roster to match, release a seat, or say what must happen outside the lock first.
     *
     * [asked] is the controller's answer, when it was asked, and the partition episode it was asked
     * about. [released] is the seat an earlier pass released, if any. [vetted] is the policy's answer,
     * once it was asked: it is acted on only while the verdict is still a [SeatDecision.Newcomer], so a
     * seat the key gained meanwhile is restored instead. [helloPrincipal] is who the id's link was
     * attested as when the room took the Hello (on a hub, not always the link that sent it:
     * [currentOnHelloLink]): every pass first checks the id still reaches that link
     * ([currentOnHelloLink]), and every arm then reads a challenge it ended as no longer current.
     */
    private fun settleSeat(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        standing: PersonaStanding,
        generation: Long,
        pass: ReturnPass?,
        helloPrincipal: Principal?,
        asked: AskedWindow?,
        released: PeerId?,
        vetted: AdmissionDecision?,
        exchange: SeatExchange,
    ): SeatOutcome = lock.withLock {
        // Read in the section that decides, so a recovery the controller is told of after the lock
        // names when the seat changed. Read at the call, it could name an instant after this id's
        // next drop, and the controller would take it as the end of that newer window (#3675).
        val decidedAtMs = clock().toEpochMilliseconds()
        val current = currentOnHelloLink(joinerPeerId, generation, helloPrincipal)
        val persona = (standing as? PersonaStanding.Proven)?.claim?.persona
        val delegation = (standing as? PersonaStanding.Proven)?.delegation?.valid
        val basis = standing.basis
        val decision = decideUnderRevocation(joinerPeerId, keyed.key, persona, basis, pass, decidedAtMs)
        // A persona no longer proven acts on no window answer, so a spent one is settled here first.
        val outcome = settleSpentWindow(joinerPeerId, current, decision, asked, refusing = standing is PersonaStanding.Refused)
            ?: toldSuperseded(joinerPeerId, keyed, generation, asked)
            ?: settlePersona(joinerPeerId, keyed, generation, current, standing, asked, decidedAtMs)
            ?: releaseUnshown(keyed.key, basis, current, asked, decidedAtMs)
            ?: pinFirst(standing, current, decision, asked, vetted)
            ?: when (decision) {
            is SeatDecision.Restore ->
                refusedForPersona(joinerPeerId, keyed, persona, generation, seat = joinerPeerId)
                    ?: settleRestore(joinerPeerId, generation, current, asked, decidedAtMs)
            is SeatDecision.ReleaseAndAdmit -> settleRelease(joinerPeerId, keyed, persona, delegation, generation, current, decision.released, pass, helloPrincipal, vetted, decidedAtMs)
            SeatDecision.KeyConflict -> if (retire(joinerPeerId, generation)) {
                SeatOutcome.Refused(
                    AdmitMessage.Reject("key-conflict: ${joinerPeerId.value} is held by another device", RejectCode.KeyConflict, keyed.joinerNonce),
                )
            } else {
                SeatOutcome.Stale
            }
            is SeatDecision.RestoreUnderNewId ->
                refusedForPersona(joinerPeerId, keyed, persona, generation, seat = decision.previous)
                    ?: settleRestoreUnderNewId(joinerPeerId, generation, current, decision.previous, asked, helloPrincipal, decidedAtMs)
            is SeatDecision.Newcomer -> settleNewcomer(joinerPeerId, keyed, persona, delegation, generation, current, decision, helloPrincipal, vetted, decidedAtMs)
            SeatDecision.Returning ->
                if (retire(joinerPeerId, generation)) admitReturning(joinerPeerId, keyed, persona, basis, checkNotNull(pass) { "only a pass decides Returning" }, helloPrincipal, decidedAtMs) else SeatOutcome.Stale
        }
        claimOrRelease(exchange, outcome).also { settled ->
            if (released != null && (settled is SeatOutcome.Admitted || settled is SeatOutcome.Superseded)) {
                logger.info { "room.seat.released peer=${released.value} readmitted=${joinerPeerId.value}" }
            }
        }
    }

    /**
     * What the host holds of a joiner's persona while it decides the joiner's seat: the judgement
     * [handleProof] made, and any [rejudge] made since.
     */
    private sealed interface PersonaStanding {
        /** The good delegation this joiner showed, as far as it has been judged (#4261), or `null`. */
        val basis: GrantBasis? get() = (this as? Proven)?.delegation?.basis

        /** The proof claims no persona: the joiner is decided as its device. */
        data object AsDevice : PersonaStanding

        /**
         * [claim]'s key is valid for its persona, judged against [against], the cache entry that persona
         * had then (`null` for none). It stands only while the cache still holds that same entry.
         * [delegation] is the good one it showed beside its proof, or `null` for none (#4261).
         * [unheard] is the revocation list it showed that the host has not merged yet, since its cache
         * held no entry for the persona: tried again once the joiner is admitted ([rememberAdmitted]).
         */
        class Proven(
            val claim: KeyAdmission.PersonaClaim,
            val against: PersonaGraph?,
            val delegation: DelegationStanding? = null,
            val unheard: ByteArray? = null,
        ) : PersonaStanding

        /** Judged again, and no longer proven, or the check could not run: refuse with [reason] and [code]. */
        class Refused(val reason: String, val code: RejectCode) : PersonaStanding
    }

    /**
     * A delegation the host found good for the joiner (#4261): what it was judged on, so it can be judged
     * again, and the [judgement], which says under [lock] whether it still stands. A delegation that does
     * not hold has no standing: the joiner is then a persona acting for nobody. [pinned] says the host has
     * pinned the person since ([pinPerson]), and is carried through a [rejudge].
     */
    private class DelegationStanding(
        val personStatements: List<PersonaStatement>,
        val judgement: DelegationJudgement,
        val valid: DelegationVerdict.Valid,
        val pinned: Boolean = false,
    ) {
        val basis: GrantBasis = GrantBasis(valid)

        fun pinned(): DelegationStanding = DelegationStanding(personStatements, judgement, valid, pinned = true)
    }

    /**
     * **Under [lock].** [SeatOutcome.Pin] when this pass would seat the joiner on a delegation whose person
     * the host has not pinned, and `null` otherwise (#4261).
     *
     * Before the seat, not after it: the host keeps news of a person it holds, and drops news of one it does
     * not ([PersonaCache.hear]), so a revocation that came while the Welcomes went out would be lost, and
     * the agent's next return would find its delegation good. And never before the policy has said yes:
     * anyone can sign a delegation from a persona they made up, and a host that pinned each would let
     * strangers fill its cache. An open policy says yes to them all, so there each stranger it admits does pin
     * a person they may have made up, until the delegation runs out. The cache's `revocationCap` does not
     * limit that: past it the cache warns, and refuses nothing. The delegation's life does, as the pass's
     * does for the stranger's own persona.
     *
     * So any revocation heard before the host holds the person is lost, whether the agent has knocked or
     * not. A person whose own device joins shows the list again, and is held by then ([rememberAdmitted]).
     * It is lost for good when that device is refused, or never finishes joining, or when the app hands the
     * cache a list and ignores [HearOutcome.NotCached].
     */
    private fun pinFirst(standing: PersonaStanding, current: Boolean, decision: SeatDecision, asked: AskedWindow?, vetted: AdmissionDecision?): SeatOutcome? {
        val proven = standing as? PersonaStanding.Proven ?: return null
        val delegation = proven.delegation?.takeIf { !it.pinned } ?: return null
        // A spent window restores its seat even for a challenge that is over: [settleRestore].
        if (!current && asked?.answer != WindowAnswer.Restored) return null
        val seats = when (decision) {
            is SeatDecision.Restore, is SeatDecision.RestoreUnderNewId, SeatDecision.Returning -> true
            is SeatDecision.Newcomer, is SeatDecision.ReleaseAndAdmit -> vetted is AdmissionDecision.Admit
            SeatDecision.KeyConflict -> false
        }
        return if (seats) SeatOutcome.Pin(proven, delegation) else null
    }

    /**
     * **Under [lock].** What a persona joiner's [standing] says before the seat is decided: `null` to go
     * on and decide it, and otherwise:
     * - [SeatOutcome.Rejudge] when the proof was judged against another entry than
     *   [HostAdmission.personas] holds for its persona now. A merge changed it after the judgement — a
     *   revocation another joiner carried, say — so the host judges again before it seats anyone
     *   (ProVerif finding F5): the cache is read here, under the lock that decides, and a judgement
     *   made against an older entry decides nothing. Compared by identity: the cache replaces an entry
     *   whole on every change and keeps it on a merge that adds nothing, so a revocation is never
     *   missed and another admission of the persona costs no second judgement. This holds on every
     *   pass, the one after a [SeatOutcome.Released] included: a joiner whose policy `Admit` released
     *   a seat, and whose key a revocation then reached before the pass that seats it, is refused, and
     *   the released seat stays released. That seat was given up on what the host knew when it
     *   decided, and refusing the revoked key matters more than keeping it.
     *   The same goes for the delegation the joiner showed, against what the cache holds and has heard of
     *   the person, and [nowMs] (#4261). One that no longer holds refuses nobody: the joiner is decided
     *   again as a persona acting for nobody.
     * - [SeatOutcome.Stale] instead of a rejudge when the challenge is no longer current and [asked]
     *   holds no spent window `Success`: nothing is owed such an exchange, so it is not judged again.
     * - for [PersonaStanding.Refused], its refusal while the challenge is still current, and
     *   [SeatOutcome.Stale] otherwise. A refused joiner is seated nowhere, a held seat included, so
     *   even a restore that would go on for a challenge no longer current does not.
     *
     * The cache read takes the cache's own lock inside [lock]. It is a read of memory that never
     * suspends, and the cache calls nothing back while it holds its lock, so the two never wait on each
     * other the other way round.
     */
    private fun settlePersona(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        generation: Long,
        current: Boolean,
        standing: PersonaStanding,
        asked: AskedWindow?,
        nowMs: Long,
    ): SeatOutcome? =
        when (standing) {
            PersonaStanding.AsDevice -> null
            is PersonaStanding.Proven -> when {
                hostPersonas().graph(standing.claim.persona) === standing.against &&
                    standing.delegation?.judgement?.stands(nowMs) != false -> null
                !current && asked?.answer != WindowAnswer.Restored -> SeatOutcome.Stale
                else -> SeatOutcome.Rejudge(standing)
            }
            is PersonaStanding.Refused ->
                if (current && retire(joinerPeerId, generation)) {
                    SeatOutcome.Refused(AdmitMessage.Reject(standing.reason, standing.code, keyed.joinerNonce))
                } else {
                    SeatOutcome.Stale
                }
        }

    /**
     * **Under [lock].** A refusal when the seat a restore would give [joinerPeerId] back, [seat], was
     * admitted as another persona than [persona], the one this exchange's proof was judged for; `null`
     * when they agree, and the restore goes on.
     *
     * A restore keeps the seat's [Member.persona], so without this a key that held a seat as a persona
     * could come back claiming none, be judged as its device, and keep the persona on every roster
     * after the persona revoked it. The other way, a device seat restored as a persona, would stamp a
     * persona on a seat nobody proved it for at admission. So both are refused: a seat is restored
     * only as what it was admitted as.
     */
    private fun refusedForPersona(joinerPeerId: PeerId, keyed: KeyedHello, persona: PersonaId?, generation: Long, seat: PeerId): SeatOutcome? {
        val held = checkNotNull(admittedById[seat]) { "a restore names a held seat" }.persona
        if (held == persona) return null
        logger.info { "room.seat.persona-mismatch peer=${joinerPeerId.value} seat=${seat.value} held=${held?.value} proven=${persona?.value}" }
        return if (retire(joinerPeerId, generation)) {
            SeatOutcome.Refused(
                AdmitMessage.Reject(
                    "persona-unproven: ${seat.value} was admitted as ${held?.value ?: "its device"}, and this proof shows ${persona?.value ?: "no persona"}",
                    RejectCode.PersonaUnproven,
                    keyed.joinerNonce,
                ),
            )
        } else {
            SeatOutcome.Stale
        }
    }

    /**
     * **Under [lock].** The key → seat decision for [claimedId] and the proven [key], with revocation
     * applied first (Decided 14; Amendment A § 1.5, moved here from 1.5).
     *
     * A seat of [key] admitted before [key]'s revocation cutoff ([HostAdmission.revocations]) is not
     * the device's to come back to:
     * - the claimed id's own is answered [SeatDecision.ReleaseAndAdmit], and [settleRelease] decides
     *   the key again without it: a newcomer, which the policy must admit before the seat is
     *   released, or a return on a pass issued at or after the cutoff, for which it is released at
     *   once, unvetted;
     * - any other is left out of what [decideSeat] reads, so it can never come back as
     *   [SeatDecision.RestoreUnderNewId]. A partitioned one then ends when its window does.
     *
     * Revoking does not evict (Decided 12): a seat is only ever given up here, when a Hello under its
     * key and its own id asks for it back, or in [releaseUnshown]. Checked per key, so once for every seat that key holds, before any restore
     * verdict is trusted.
     *
     * [pass] is the pass [GrantTrust] found good when the joiner's Proof was checked ([returnPass]): one
     * it presented (#3222), or the last one this host signed its key (Decided 34, #3745). It decides [SeatDecision.Returning] only where no seat does (rules 6–7),
     * and only while it is still good at [nowMs]: its revocation and its end are read again here, under
     * the lock that decides, so a device revoked, or a pass run out, while its exchange was asking about
     * a seat is not let in unvetted. Revocation is by the pass's own date (Decided 27): a pass issued
     * after the cutoff is good, so a revoked device that was admitted again comes back on its new pass.
     *
     * The cutoff is the later of [key]'s and, for a joiner proven as [persona], that persona's
     * (personas Task 5.5): the host revokes a member by its persona when it had one, so a revocation of
     * the persona stops every device of it coming back on an older pass or seat.
     *
     * A seat is restored only as what the policy vetted, so one admitted on another delegation than the one
     * this exchange showed good, [basis], is treated as a revoked one is (#4261, [vettedOtherwise]). A
     * restore keeps the seat's [Member.actingFor], so without this a revoked agent would keep naming its
     * person on the roster. And a [pass] is good only beside the delegation it was given on, or, given to
     * the agent as itself, beside none ([Grant.basis]): with any other the policy is asked, as at a first
     * join (ruled 2026-12-24). [basis] is read here, under the lock that decides, so a delegation that
     * stopped holding while the exchange waited does not carry its pass.
     */
    private fun decideUnderRevocation(claimedId: PeerId, key: DidKey, persona: PersonaId?, basis: GrantBasis?, pass: ReturnPass?, nowMs: Long, without: PeerId? = null): SeatDecision {
        val held = if (without == null) heldSeats() else heldSeats() - without
        val cutoff = memberCutoff(key, persona)
        val holdsValidGrant = pass != null && pass.grant.stillGood(cutoff, nowMs) && pass.grant.basis == basis
        val revoked = held.filter { (id, seat) ->
            seat.key == key && ((cutoff != null && membershipOf(id).admittedAtMs < cutoff) || vettedOtherwise(id, persona, basis))
        }.keys
        if (claimedId in revoked) {
            logger.info { "room.seat.revoked peer=${claimedId.value}: its device was revoked after it was admitted, or it was not admitted on the delegation it shows now" }
            return SeatDecision.ReleaseAndAdmit(released = claimedId)
        }
        return decideSeat(claimedId, key, held - revoked, holdsValidGrant)
    }

    /**
     * **Under [lock].** Whether the seat [id] was admitted on a delegation that is not the one the holder of
     * its key shows good now, [basis] (#4261): it names a person nobody shows it acts for any more.
     */
    private fun lostItsBasis(id: PeerId, basis: GrantBasis?): Boolean =
        membershipOf(id).passForm.basis.let { it != null && it != basis }

    /**
     * **Under [lock].** Release a partitioned seat of the proven [key] that has [lostItsBasis], or `null` when
     * there is none (#4261). One a pass: the next decides again, and finds the next one.
     *
     * An agent that comes back under a new id leaves its old seat partitioned under the old one, where the
     * next heartbeat would heal it, still naming the person, whatever the policy says of the new id. So it
     * goes before the policy is asked, as the claimed id's own does ([settleRelease]). A connected seat is a
     * member who is here, and stays: a revocation evicts nobody (Decided 12).
     *
     * **Best effort, unlike the claimed id's own seat.** Only a pass of [settleSeat] looks, so a seat that
     * drops after the last look stays, naming the person, until its window ends, or heals. Two orders get
     * there, both accepted: a connected seat may drop a moment after an exchange as well, and neither seats
     * anyone the policy did not vet.
     *
     * - [asked] holds a spent window `Success`. That answer restores another seat of this key, and must be
     *   acted on first, so nothing is released here, and the restore ends the exchange.
     * - The policy runs out or throws, or the pin fails. The exchange ends with no further pass.
     *
     * Nothing is released for a challenge no longer [current].
     */
    private fun releaseUnshown(key: DidKey, basis: GrantBasis?, current: Boolean, asked: AskedWindow?, decidedAtMs: Long): SeatOutcome? {
        if (!current || asked?.answer == WindowAnswer.Restored) return null
        val seat = admittedById.values.firstOrNull { it.key == key && it.liveness is Liveness.Partitioned && lostItsBasis(it.id, basis) } ?: return null
        logger.info { "room.seat.delegation-not-shown peer=${seat.id.value}: released before its key is decided" }
        return SeatOutcome.Released(seat.id, releaseHeldSeat(seat.id), decidedAtMs)
    }

    /**
     * **Under [lock].** Whether the seat [id] was admitted on another delegation than [basis], or on one
     * where [basis] is `null`, or on none where it is not (#4261). A plain seat asked for as another
     * persona is not one of these: [refusedForPersona] refuses that.
     */
    private fun vettedOtherwise(id: PeerId, persona: PersonaId?, basis: GrantBasis?): Boolean {
        val vetted = membershipOf(id).passForm
        return vetted.basis != basis && (vetted.basis != null || vetted.persona == persona)
    }

    /**
     * **Under [lock].** [SeatDecision.ReleaseAndAdmit]: the claimed id's seat [released] is to be given
     * up — held partitioned under another key (Decided 18), or held under this key and revoked since
     * its admission (Decided 14) — and the key decided again without it.
     *
     * **Vetted before released** (#3220, the coordinator's ruling on #3699's review). When the key
     * decided without the seat is a [SeatDecision.Newcomer], the policy is asked first, with the seat
     * still held, and the seat is released only in the pass that holds its `Admit`; the next pass then
     * seats the newcomer, unless its challenge ended in between (a `Goodbye`, a newer Hello, the
     * deadline, or its link attested anew, [currentOnHelloLink]) or its key gained a seat meanwhile. A
     * refusal is sent with the seat untouched, and a policy that throws or runs
     * out the challenge releases nothing, so a newcomer the policy does not admit cannot evict a
     * partitioned member by knocking under its id. If the member heals meanwhile, the decision is no
     * longer a release: a different key meets a connected seat, [SeatDecision.KeyConflict].
     *
     * One seat is released before the policy answers: the joiner's own, admitted on a delegation it does not
     * show good now (#4261). It proved the key that seat was admitted under, so another device cannot bring
     * this about by knocking. Someone who can rewrite the agent's own frames can, by stripping the
     * delegation, which rides unsigned; they could drop its frames and cost it the seat as well. The seat
     * is no longer what the policy vetted. Held until an `Admit`, it would outlive a
     * refusal, and heal on the next heartbeat still naming the person. The other way round, a seat admitted
     * as the agent itself, now shown a delegation, is still what the policy vetted: it is kept, and
     * released only for the policy's `Admit` of the agent as that person's.
     *
     * When the key decided without the seat is not a newcomer — it holds a partitioned seat of its
     * own, or a good pass (#3222) — nothing is vetted, and the seat is released at once.
     */
    private fun settleRelease(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        persona: PersonaId?,
        delegation: DelegationVerdict.Valid?,
        generation: Long,
        current: Boolean,
        released: PeerId,
        pass: ReturnPass?,
        helloPrincipal: Principal?,
        vetted: AdmissionDecision?,
        decidedAtMs: Long,
    ): SeatOutcome {
        if (!current) return SeatOutcome.Stale
        val afterRelease = decideUnderRevocation(joinerPeerId, keyed.key, persona, delegation?.let(::GrantBasis), pass, decidedAtMs, without = released)
        val ownSeatLostItsBasis = admittedById[released]?.key == keyed.key && lostItsBasis(released, delegation?.let(::GrantBasis))
        if (!ownSeatLostItsBasis && afterRelease is SeatDecision.Newcomer && vetted !is AdmissionDecision.Admit) {
            return settleNewcomer(joinerPeerId, keyed, persona, delegation, generation, current, afterRelease, helloPrincipal, vetted, decidedAtMs)
        }
        return SeatOutcome.Released(released, releaseHeldSeat(released), decidedAtMs)
    }

    /**
     * **Under [lock].** A [SeatDecision.Newcomer], which the host's policy decides (#3220).
     *
     * Before the policy has answered ([vetted] null), a current challenge asks it ([SeatOutcome.Vet]),
     * with the request built from [newcomer], the Hello and [helloPrincipal] ([newcomerRequest]). Once it has, the answer is
     * acted on if the challenge is still the one it answered: [AdmissionDecision.Admit] seats the
     * joiner with its terms, [AdmissionDecision.Reject] refuses it with its code. A challenge no
     * longer current seats nobody and refuses nobody: a newer Hello from the same sender owes the
     * answer now, and a refusal would end that joiner (census P6).
     *
     * [current] is [currentOnHelloLink]'s verdict for this pass, so the request is built, and an answer
     * acted on, only while the id still reaches the link that said Hello. Every field of the request
     * describes that link, the principal included: it is [helloPrincipal], captured at the Hello and
     * never read again, and the admitted [Member.principal] is the same value. On a hub the capture
     * is a roster read, so it can name a link that took the id after the Hello was delivered: see
     * [currentOnHelloLink].
     */
    private fun settleNewcomer(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        persona: PersonaId?,
        delegation: DelegationVerdict.Valid?,
        generation: Long,
        current: Boolean,
        newcomer: SeatDecision.Newcomer,
        helloPrincipal: Principal?,
        vetted: AdmissionDecision?,
        decidedAtMs: Long,
    ): SeatOutcome {
        if (!current) return SeatOutcome.Stale
        if (vetted == null) return SeatOutcome.Vet(newcomerRequest(newcomer, keyed, helloPrincipal, persona, delegation))
        if (!retire(joinerPeerId, generation)) return SeatOutcome.Stale
        return when (vetted) {
            is AdmissionDecision.Admit -> admitNewMember(joinerPeerId, keyed, persona, delegation?.let(::GrantBasis), vetted.grant, decidedAtMs, principal = helloPrincipal)
            is AdmissionDecision.Reject -> {
                logger.info { "room.admit.policy-refused peer=${joinerPeerId.value} code=${vetted.code.id}" }
                SeatOutcome.Refused(AdmitMessage.Reject("refused by the host's admission policy", vetted.code, keyed.joinerNonce))
            }
        }
    }

    /**
     * **Under [lock].** Whether [joinerPeerId]'s challenge [generation] is still current **and** the id
     * still reaches the link that said Hello: the one [helloPrincipal] was attested for, captured when
     * the challenge was opened ([challengeJoiner]). When the challenge is current but the link is not,
     * this ends the exchange: it retires the challenge, so every arm reads it as no longer current, and
     * nothing is sent. Every pass of [settleSeat] decides on this, and so does a failure arm before it
     * refuses ([retireOnHelloLink]).
     *
     * The link can change at any suspension of an exchange, outside [lock]: while the proof is checked,
     * a pass is checked, the reconnect window is asked, or the policy decides. A mux hub gives an id to
     * a link authenticated as someone else only once the holder's link has ended (#3790), and a mesh
     * may do so before (#2387). A peer id is no secret, so either way that second link can take the id
     * without a Hello, and the challenge stays current (#3773's review). Nothing the exchange could do
     * then is about the second link: not asking
     * the policy, which would put the second link's principal beside the first link's key in one
     * request; not an admit, which would seat the second link under the first one's key; not the seat
     * release an admit unlocks ([settleRelease]); and not a refusal, which would carry the first
     * joiner's nonce to the second link.
     *
     * The baseline is the Hello's link, never a later read: a read at the first pass would already
     * name the second link if it took the id over before then, and every comparison after would agree
     * with it.
     *
     * The baseline itself has the same blind spot, one step earlier. It is read from the roster when
     * the room takes the Hello, and the hub updated that roster when it *delivered* the Hello, before
     * the spool handed it on. A second link that takes the id in that gap is the baseline, and this
     * check then passes whenever that link holds the id. On a mux hub that needs the Hello's own link
     * to have ended in the gap (#3790). Closing the rest needs the Hello's own principal, stamped on
     * the frame by the hub (#3808).
     *
     * Nothing is sent because the only link this id reaches now is one that never said Hello, as when
     * a sender leaves the seam mid-exchange ([runDetectorRouteWatcher]). The joiner whose Hello it was
     * recovers by saying Hello again, which opens a newer challenge, and a real reconnect does that
     * anyway. Logged once per exchange: the next pass finds the challenge retired, and reads nothing
     * else.
     */
    private fun currentOnHelloLink(joinerPeerId: PeerId, generation: Long, helloPrincipal: Principal?): Boolean =
        pendingChallenges.isCurrent(joinerPeerId, generation) && stillOnHelloLink(joinerPeerId, generation, helloPrincipal)

    /**
     * **Under [lock].** The link half of [currentOnHelloLink]: whether [joinerPeerId] still reaches the
     * link [helloPrincipal] was attested for at the Hello. When it does not, the exchange ends here: its
     * challenge [generation] is retired, if it is still current, and the caller sends nothing.
     * [helloPrincipal] is a roster read made when the room took the Hello, so on a hub it is not
     * necessarily the sender's (#3790, #3808): see the baseline paragraph on [currentOnHelloLink].
     *
     * [sendChallenge] asks this alone, so a challenge a newer Hello has replaced still goes out as it
     * did before (#3810): that joiner drops it by its nonce, and a Proof answering it is dropped by
     * [PendingChallenges.take], never refused.
     */
    private fun stillOnHelloLink(joinerPeerId: PeerId, generation: Long, helloPrincipal: Principal?): Boolean {
        if (attestedPrincipal(joinerPeerId) == helloPrincipal) return true
        retire(joinerPeerId, generation)
        logger.info { "room.admit.principal-changed peer=${joinerPeerId.value}: its link was attested anew mid-exchange; the exchange ends" }
        return false
    }

    /**
     * [currentOnHelloLink], then [retire], under [lock]: whether the exchange still owes the joiner a
     * refusal. False sends nothing, whether the challenge went stale or the id's link changed since the
     * Hello. Only [refuseOnHelloLink] asks it.
     */
    private fun retireOnHelloLink(joinerPeerId: PeerId, generation: Long, helloPrincipal: Principal?): Boolean =
        lock.withLock { currentOnHelloLink(joinerPeerId, generation, helloPrincipal) && retire(joinerPeerId, generation) }

    /**
     * End [joinerPeerId]'s exchange with a refusal of [reason] and [code], answering the nonce of
     * [keyed], its Hello, if the challenge [generation] still owes one on the link that said Hello
     * ([retireOnHelloLink]). Every refusal sent once the host has opened a challenge, outside the pass
     * that decides a seat, is sent from here (#3810): a sign failure ([sendChallenge]), the three arms of
     * [handleProof], and the two failure arms of [seatProvenJoiner]. The `Reject` is built here, so
     * none of them can name another Hello's nonce, and none of them retires the challenge itself, so
     * none can send to a link that took the id over since the Hello (#3796).
     *
     * A refusal [settleSeat] decides is not sent from here: it retires the challenge in the same
     * section that decides it, and [seatProvenJoiner] sends what that pass returns.
     */
    private suspend fun refuseOnHelloLink(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        generation: Long,
        helloPrincipal: Principal?,
        reason: String,
        code: RejectCode,
    ) {
        if (!retireOnHelloLink(joinerPeerId, generation, helloPrincipal)) return
        val reject = AdmitMessage.Reject(reason, code, keyed.joinerNonce)
        runCatchingCancellable { seam.sendTo(joinerPeerId, AdmitMessage.encode(reject)) }
    }

    /** [refuseOnHelloLink] for the exchange [pending] is, from [handleProof]. */
    private suspend fun refuseOnHelloLink(sender: PeerId, pending: PendingChallenges.Pending, reason: String, code: RejectCode) =
        refuseOnHelloLink(sender, pending.keyed, pending.generation, pending.principal, reason, code)

    /**
     * **Under [lock].** The id that took [peerId]'s seat over under [key], while it still holds that
     * seat; else null. A successor that has left holds no membership for [peerId]'s Hello to take
     * back, so [peerId] is then challenged as any Hello is (review round 1 on #3614). The record is
     * kept, so [peerId] is told again should its successor be seated again.
     */
    private fun seatedSuccessorFor(peerId: PeerId, key: DidKey): PeerId? =
        supersededIds.successorFor(peerId, key)?.takeIf { it in admittedById }

    /**
     * **Under [lock].** A superseded process whose Hello was challenged before its seat was taken over
     * (#3159, Task 1.7): the Hello gate answers every later Hello from that id with a
     * [RejectCode.Superseded] `Reject` naming it (Decided 32), and this is the same answer for the one
     * that slipped in first. Read under the lock that recorded
     * the supersession ([supersedeSeat]), so whichever comes first, the old process is not seated.
     *
     * Null when [asked] holds a spent window `Success`: that answer must be acted on, and an exchange
     * whose key proved itself and won a window keeps it. [settleSpentWindow] runs first and clears
     * any such answer this pass does not act on, so the next pass reaches here.
     */
    private fun toldSuperseded(joinerPeerId: PeerId, keyed: KeyedHello, generation: Long, asked: AskedWindow?): SeatOutcome? {
        if (asked?.answer == WindowAnswer.Restored) return null
        val successor = seatedSuccessorFor(joinerPeerId, keyed.key) ?: return null
        return if (retire(joinerPeerId, generation)) {
            SeatOutcome.Refused(AdmitMessage.Reject.superseded(successor.value, keyed.joinerNonce))
        } else {
            SeatOutcome.Stale
        }
    }

    /**
     * **Under [lock].** A window `Success` ([asked]) spent the window on its seat and stopped the
     * seat's timer, so that seat can end only here. Null when [decision] acts on the answer itself — a
     * same-id restore of the seat, or, for a current challenge, its takeover under the new id — or
     * there is no spent answer to settle. When [refusing], the joiner's persona is no longer proven
     * ([PersonaStanding.Refused]) and no decision acts on the answer. Otherwise:
     * - the seat is still held, partitioned, in the episode the answer was about: it is released
     *   ([releaseHeldSeat]), with its expired `Farewell` enqueued to the other members in this
     *   section. Nobody can restore it now: the next ask, same id or new, is refused.
     * - the seat is gone: its expired `Farewell` is enqueued here, as [ExpiryVerdict.AlreadyGone]
     *   does, so a star bystander does not keep it. The departure this is written for is its
     *   detector's `PeerLost`, which tells no one because an expiry normally does, and this window will
     *   never expire. Others have announced themselves already — a [SeatDecision.ReleaseAndAdmit] by a
     *   claimant under another key, or a newer episode's expiry — and then the `Farewell` is a repeat,
     *   which a bystander drops. A takeover by another exchange can only follow a newer episode's ask,
     *   and an exchange that moves on to ask about or wait for another seat forgets its answer first
     *   ([seatProvenJoiner]), so a `Superseded` departure is never followed by an expired one.
     * - the seat healed, or was partitioned again in a newer episode: null. A healed seat is a member
     *   who is here, and a newer episode has a window of its own whose expiry fans out.
     *
     * Enqueued in the deciding section, the `Farewell` precedes on every lane whatever a later pass
     * enqueues, the new member's roster `Welcome` included (#1781).
     */
    private fun settleSpentWindow(joinerPeerId: PeerId, current: Boolean, decision: SeatDecision, asked: AskedWindow?, refusing: Boolean): SeatOutcome? {
        if (asked?.answer != WindowAnswer.Restored) return null
        val seat = asked.peerId
        val actsOnIt = !refusing && when (decision) {
            is SeatDecision.Restore -> decision.peerId == seat
            is SeatDecision.RestoreUnderNewId -> current && decision.previous == seat
            else -> false
        }
        if (actsOnIt) return null
        val held = admittedById[seat]
        return when {
            held == null -> {
                propagateFarewell(seat, expired = true)
                logger.info { "room.window.spent-seat-gone peer=${seat.value} episode=${asked.episode} joiner=${joinerPeerId.value}" }
                SeatOutcome.SpentWindowSettled(seat, detached = null)
            }
            held.liveness is Liveness.Partitioned && episodeDetectedAtMs[seat] == asked.episode -> {
                logger.info { "room.window.spent-seat-released peer=${seat.value} episode=${asked.episode} joiner=${joinerPeerId.value}" }
                SeatOutcome.SpentWindowSettled(seat, releaseHeldSeat(seat))
            }
            else -> null
        }
    }

    /**
     * **Under [lock].** Hold [exchange]'s claim on the seat an [SeatOutcome.AskWindow] asks about
     * ([windowClaims]), or, when another exchange holds it, turn the ask into
     * [SeatOutcome.AwaitWindow]. Every other outcome but two acts on the last answer, so it releases
     * the exchange's claim in the section that acted. The two are [SeatOutcome.Rejudge] and
     * [SeatOutcome.Pin], which act on nothing: the exchange still holds its answer, a spent window `Success` included, and acts on it
     * once judged again, or once the person is pinned. Released there, another exchange for the seat could ask the controller about
     * the spent window, be told it is closed, and release the seat this one won.
     */
    private fun claimOrRelease(exchange: SeatExchange, outcome: SeatOutcome): SeatOutcome {
        if (outcome is SeatOutcome.Rejudge || outcome is SeatOutcome.Pin) return outcome
        if (outcome !is SeatOutcome.AskWindow) {
            releaseWindowClaim(exchange)
            return outcome
        }
        val holder = windowClaims[outcome.peerId]
        return when {
            holder == null -> {
                releaseWindowClaim(exchange)
                windowClaims[outcome.peerId] = WindowClaim(exchange)
                exchange.claimed = outcome.peerId
                outcome
            }
            holder.exchange === exchange -> outcome
            else -> {
                releaseWindowClaim(exchange)
                SeatOutcome.AwaitWindow(outcome.peerId, holder.released)
            }
        }
    }

    /** **Under [lock].** Release [exchange]'s claim, if it holds one, and wake whoever waits on it. */
    private fun releaseWindowClaim(exchange: SeatExchange) {
        val seat = exchange.claimed ?: return
        exchange.claimed = null
        val claim = windowClaims[seat]
        if (claim?.exchange === exchange) {
            windowClaims.remove(seat)
            claim.released.complete(Unit)
        }
    }

    /**
     * **Under [lock].** [SeatDecision.Restore] for [peerId], against its seat as it is now.
     *
     * - A `Success` restores the seat even when the challenge has stopped being current: the window is
     *   spent, and a newer exchange from the same joiner must find the seat connected rather than ask
     *   for it again. Only a current challenge is sent its burst.
     * - A **connected** seat — never partitioned, or healed by a heartbeat since the controller was
     *   asked — is restored without the controller: there is no window to consult, and a refusal about
     *   a partition that is over does not release a member who is here (Decided 18, 30).
     * - A **partitioned** seat needs the controller's answer about its current partition episode, and
     *   is asked again if the answer it has was about an earlier one.
     * - `WindowNotYetOpen` restores: the seat is held, and the controller is behind.
     * - A refusal releases the seat, but only once this room has seen the controller's `WindowOpened`
     *   for the episode ([windowOpenedEpisodeMs]). Before that the controller may still hold the
     *   previous episode's window, spent or expired, and its refusal is about that one: the default
     *   controller opens a window on a launched coroutine after the partition, so a Proof can land in
     *   between. Read as "not open yet", it restores.
     */
    private fun settleRestore(peerId: PeerId, generation: Long, current: Boolean, askedAny: AskedWindow?, decidedAtMs: Long): SeatOutcome {
        val held = checkNotNull(admittedById[peerId]) { "a Restore names a held seat" }
        // An answer about another seat — one an earlier pass meant to take over under this id — says
        // nothing about this one.
        val asked = askedAny?.takeIf { it.peerId == peerId }
        if (asked?.answer == WindowAnswer.Restored) return restoreSeat(held, owesBurst = retire(peerId, generation), decidedAtMs)
        if (!current) return SeatOutcome.Stale
        if (held.liveness !is Liveness.Partitioned) return restoreSeat(held, owesBurst = retire(peerId, generation), decidedAtMs)
        val episode = checkNotNull(episodeDetectedAtMs[peerId]) { "a host records the episode of every seat it partitions" }
        if (asked == null || asked.episode != episode) return SeatOutcome.AskWindow(peerId, episode)
        return when (asked.answer) {
            WindowAnswer.Refused -> if (windowOpenedEpisodeMs[peerId] == episode) {
                SeatOutcome.Released(peerId, releaseHeldSeat(peerId), decidedAtMs)
            } else {
                logger.debug { "room.restore.refusal-before-window peer=${peerId.value} episode=$episode: read as not open yet" }
                restoreSeat(held, owesBurst = retire(peerId, generation), decidedAtMs)
            }
            WindowAnswer.NotYetOpen -> restoreSeat(held, owesBurst = retire(peerId, generation), decidedAtMs)
            // Handled before either can reach here: a Success above, a throw by [seatProvenJoiner].
            WindowAnswer.Restored, WindowAnswer.Failed -> error("window answer ${asked.answer} is settled before the seat is")
        }
    }

    /**
     * **Under [lock].** [SeatDecision.RestoreUnderNewId]: the joiner's key holds the partitioned seat
     * [previous], and the joiner claimed an id with no seat (#3213; Decided 19, 30).
     *
     * The controller is asked about [previous]'s current partition episode, as a same-id restore asks
     * about its own (see [settleRestore], whose rules about a refusal and `WindowNotYetOpen` this
     * follows). A `Success`, a `WindowNotYetOpen`, or a refusal before this room has seen the
     * episode's `WindowOpened` takes the seat over ([supersedeSeat]); a refusal after it releases the
     * seat, and the next pass decides again without it (Decided 23).
     *
     * Unlike a same-id restore, a `Success` for a challenge that is **no longer current** seats
     * nobody. A same-id restore can bring its seat back and leave the newer exchange to find it
     * connected, but here there is no seat under the claimed id to bring back, and the exchange may
     * have ended in a `Goodbye`: taking the seat over then would admit a peer that has left. The
     * window is spent all the same, so nobody else can restore the seat either, and
     * [settleSpentWindow] releases it in that pass, before this is reached: the other members hear
     * its expired `Farewell` then, and a later Hello from the sender is an ordinary admission.
     */
    private fun settleRestoreUnderNewId(
        joinerPeerId: PeerId,
        generation: Long,
        current: Boolean,
        previous: PeerId,
        askedAny: AskedWindow?,
        helloPrincipal: Principal?,
        decidedAtMs: Long,
    ): SeatOutcome {
        if (!current) return SeatOutcome.Stale
        val held = checkNotNull(admittedById[previous]) { "a RestoreUnderNewId names a held seat" }
        check(held.liveness is Liveness.Partitioned) { "a RestoreUnderNewId names a partitioned seat" }
        val episode = checkNotNull(episodeDetectedAtMs[previous]) { "a host records the episode of every seat it partitions" }
        val asked = askedAny?.takeIf { it.peerId == previous && it.episode == episode } ?: return SeatOutcome.AskWindow(previous, episode)
        return when (asked.answer) {
            WindowAnswer.Restored, WindowAnswer.NotYetOpen -> supersedeSeat(joinerPeerId, generation, held, helloPrincipal, decidedAtMs)
            WindowAnswer.Refused -> if (windowOpenedEpisodeMs[previous] == episode) {
                SeatOutcome.Released(previous, releaseHeldSeat(previous), decidedAtMs)
            } else {
                logger.debug { "room.supersede.refusal-before-window peer=${previous.value} episode=$episode: read as not open yet" }
                supersedeSeat(joinerPeerId, generation, held, helloPrincipal, decidedAtMs)
            }
            // A throw is settled by [seatProvenJoiner] before the seat is.
            WindowAnswer.Failed -> error("window answer ${asked.answer} is settled before the seat is")
        }
    }

    /**
     * **Under [lock].** Take [held]'s partitioned seat over for [joinerPeerId], all in this critical
     * section: [held] leaves with [LeaveReason.Superseded], the other members' `Farewell` naming the
     * successor is enqueued, and the joiner is added with [held]'s identity and key. The joiner
     * inherits the membership, so the identity is the one the seat was admitted with, not this
     * Hello's, as [restoreSeat] keeps it for a same-id restore. Its [Member.principal] is
     * [helloPrincipal], the principal captured when the room took the Hello, which [currentOnHelloLink]
     * found the id still attested as in this section.
     *
     * The order is the one #1781 needs on every lane: the `Farewell` is enqueued here, before the
     * roster `Welcome` [admitMember] enqueues for the new member later in this section, so no
     * member hears `Welcome(new)` and then `Farewell(old)` for a membership that has moved, and every
     * member present for it reads `Left(old, Superseded(new))`, then `Joined(new)`. A member whose
     * link was down hears neither: its admission burst names `new`, which it hears as `Joined(new)`,
     * and its roster rebuild drops `old` later with [LeaveReason.Unobserved] (#3615).
     */
    private fun supersedeSeat(joinerPeerId: PeerId, generation: Long, held: Member, helloPrincipal: Principal?, decidedAtMs: Long): SeatOutcome {
        if (!retire(joinerPeerId, generation)) return SeatOutcome.Stale
        val previous = held.id
        // The joiner inherits the membership's admission and terms with its seat, under a new id
        // (#3215): a takeover is a restore, not an admission, so it neither asks the policy nor moves
        // the instant a revocation is compared with (Decided 14).
        val inherited = membershipOf(previous)
        val detached = checkNotNull(detachMember(previous, LeaveReason.Superseded(by = joinerPeerId))) {
            "the superseded seat was read under this lock"
        }
        fanOutToOtherMembers(previous, AdmitMessage.Farewell(previous.value, supersededBy = joinerPeerId.value))
        // Before the joiner is added, which forgets its own id should it have been superseded once.
        supersededIds.record(previous, held.key, successor = joinerPeerId)
        logger.info { "room.seat.superseded peer=${previous.value} by=${joinerPeerId.value}" }
        val admitted = admitMember(joinerPeerId, held.identity, held.key, held.persona, inherited.admittedAtMs, inherited.terms, inherited.passForm, helloPrincipal)
        // The device holds the pass it had under its old id (#3711), and the host the last it signed (#3745).
        admitted.burst.membership.lastSentNotAfter = inherited.lastSentNotAfter
        admitted.burst.membership.lastPass = inherited.lastPass
        return SeatOutcome.Superseded(previous, detached, admitted.burst, decidedAtMs)
    }

    /** [PendingChallenges.retire], read as "this exchange still owes its joiner an answer". */
    private fun retire(joinerPeerId: PeerId, generation: Long): Boolean = pendingChallenges.retire(joinerPeerId, generation)

    /**
     * **Under [lock].** The seats the host holds for its joiners, as [decideSeat] reads them. The host's
     * own seat is never among them: [admittedById] holds other peers only.
     *
     * [Seat.lastContact] is the member's detector's [HeartbeatPartitionDetector.lastHeard], which
     * breaks the tie between several partitioned seats of one key (Decided 30). Only partitioned
     * seats are compared, and on a host a seat is partitioned only by its own detector, so the
     * fallbacks are reached only where the detector has already stopped and the seat is about to go:
     * between a `Goodbye`'s [stopDetector] and its removal, and during [leave]'s tear-down. There a
     * partitioned seat falls back to when its partition was noticed, and a connected one, which is
     * never compared, to the distant past.
     */
    private fun heldSeats(): Map<PeerId, Seat> = admittedById.mapValues { (id, member) ->
        val partitioned = member.liveness as? Liveness.Partitioned
        Seat(
            key = member.key,
            liveness = if (partitioned != null) SeatLiveness.Partitioned else SeatLiveness.Connected,
            lastContact = detectors[id]?.detector?.lastHeard ?: partitioned?.since ?: Instant.DISTANT_PAST,
        )
    }

    /**
     * **Under [lock].** Bring [held] — the seat the decision just read, under this same acquisition —
     * back as [Liveness.Connected], with the member it was admitted as: its identity, key and
     * principal belong to the membership, not to this Hello. So a restore keeps the held member's
     * identity, and a rebuilt process's new `displayName` and `deviceId` are dropped. It keeps its
     * membership too ([memberships]): its id, which is how the joiner tells this from a fresh
     * admission, and its admission instant and terms.
     * [owesBurst]: this exchange still owes the joiner its Welcome burst.
     */
    private fun restoreSeat(held: Member, owesBurst: Boolean, decidedAtMs: Long): SeatOutcome {
        val member = checkNotNull(updateMemberLiveness(held.id, Liveness.Connected)) { "the seat was read under this lock" }
        val endedPause = held.liveness is Liveness.Partitioned
        // Enqueued in the section that ended the pause, for [markPartitioned]'s reason (#3625): after
        // it, a re-detection deciding in between enqueues its `Paused` first, and this `Unpaused` then
        // releases, on every other member, a seat the host holds `Partitioned`. Only a host restores
        // a seat, so there is no role to check. Before the `Resumed` below, which
        // `PausedFanOutOrderConcurrencyTest` parks on to hold this thread inside the section.
        if (endedPause) propagateUnpaused(held.id)
        // In the section that restored the seat, like [markRecovered]'s `Recovered`, so a heal the
        // decision saw is announced before this restore and never after it. Once per partition
        // (#3215): only a restore that ends a pause is a recovery. A connected seat restored — a
        // retry whose earlier attempt the host already answered, or a restart faster than the host's
        // detector — was never seen to go, so there is nothing to announce.
        if (endedPause) emitEvent(MembershipEvent.Resumed(held.id))
        val burst = if (owesBurst) AdmissionBurst(member, admittedById.values.filter { it.id != held.id }, membershipOf(held.id)) else null
        return SeatOutcome.Restored(burst, endedPause = endedPause, decidedAtMs = decidedAtMs)
    }

    /**
     * **Under [lock].** Release a held seat the key → seat table gave up on, in the critical section
     * that decided to, so the joiner's new membership is a `Joined` rather than a silent re-admission
     * of the same id. Its `Left` carries [LeaveReason.PartitionExpired]: the hold ended and the
     * membership with it, whether its window refused it, a newcomer the policy admitted took its id
     * (Decided 18), or its own device came back revoked (Decided 14). In the last two the seat is
     * released only once the policy has admitted the joiner ([settleRelease]). The expired `Farewell`
     * to every other member is enqueued in this section
     * too, so it precedes on each lane whatever a later section enqueues about the id, the new
     * member's roster `Welcome` included (#1781). Enqueued after the lock, a second Proof's admission
     * could slip its `Welcome` in first. The caller closes the inbox.
     */
    private fun releaseHeldSeat(peerId: PeerId): DetachedMember {
        val detached = checkNotNull(detachMember(peerId, LeaveReason.PartitionExpired)) { "the released seat was read under this lock" }
        propagateFarewell(peerId, expired = true)
        return detached
    }

    /**
     * **Under [lock].** Add a new member for [joinerPeerId], from [keyed]: the Hello its joiner sent,
     * and the key it proved, which becomes [Member.key] and rides every Welcome that names the joiner.
     * [terms] are what the policy gave it, or the pass it came back on carried (#3222), recorded with
     * its membership for the pass it is to be issued (#3221). It is admitted at [admittedAtMs].
     * [returning] marks a device let back in on its pass ([SeatDecision.Returning]). [principal] is the
     * one [Member.principal] carries: see [admitMember].
     */
    private fun admitNewMember(
        joinerPeerId: PeerId,
        keyed: KeyedHello,
        persona: PersonaId?,
        basis: GrantBasis?,
        terms: GrantTerms,
        admittedAtMs: Long,
        principal: Principal?,
        returning: ReturningMark? = null,
    ): SeatOutcome.Admitted {
        val hello = keyed.hello
        val identity = MemberIdentity(displayName = hello.displayName, sessionId = hello.sessionId, deviceId = hello.deviceId)
        val passForm = passFormFor(keyed.key, persona, basis)
        return admitMember(joinerPeerId, identity, keyed.key, persona, admittedAtMs, terms, passForm, principal, returning)
    }

    /**
     * Who the passes of a member with [key], admitted as [persona] (`null` for its device), are issued
     * as and to ([PassForm], personas Task 5.5): as this host's stored persona when it acts as one
     * ([RoomDevice.passPersona]; an ephemeral one issues as its key), and to the member's persona when
     * it was admitted as one. [basis] is the delegation it was admitted on, if any.
     */
    private fun passFormFor(key: DidKey, persona: PersonaId?, basis: GrantBasis?): PassForm {
        val authority = device.passPersona?.let { GrantAuthority.Persona(it, device.key.id) } ?: GrantAuthority.Key(device.key.id)
        val subject = persona?.let { GrantSubject.Persona(it) } ?: GrantSubject.Key(key)
        return PassForm(authority, subject, persona, basis)
    }

    /**
     * The departed-member record and the held-seat key of a member with [key], admitted as [persona]:
     * its persona when it had one, so any valid device of the persona takes the seat back, and its key
     * otherwise (the wall ruled on #3949, personas Task 5.5).
     */
    private fun holderOf(key: DidKey, persona: PersonaId?): GrantSubject = persona?.let { GrantSubject.Persona(it) } ?: GrantSubject.Key(key)

    /**
     * **Host only.** The revocation cutoff that applies to a member with [key], admitted as [persona]:
     * the later of the key's and the persona's; `null` when neither was revoked. The host revokes a
     * member by its persona when it had one, and by its key otherwise (personas Task 5.5); a device the
     * host revoked on its own stays revoked whichever persona it comes back as.
     */
    private fun memberCutoff(key: DidKey, persona: PersonaId?): Long? {
        val revocations = checkNotNull(admission) { "only a host reads its revocations" }.revocations
        return listOfNotNull(revocations.notBefore(key), persona?.let { revocations.notBefore(GrantSubject.Persona(it)) }).maxOrNull()
    }

    /**
     * **Under [lock].** [SeatDecision.Returning] (#3222): the joiner's seat is gone, and its [pass] is
     * good, so it is admitted as a new member without asking the policy (Decided 1's middle tier). Its
     * membership carries the terms the pass did ([GrantIssuer.termsOf]), so the pass it is issued keeps
     * the lifetime and reach it presented, and the room's default never cuts a friend's back. The
     * host and every member present hear it as [ReturningMark], naming the id the key last held while
     * the host remembers it ([departedMembers]). Its [Member.principal] is [helloPrincipal], as for
     * every admission.
     */
    private fun admitReturning(joinerPeerId: PeerId, keyed: KeyedHello, persona: PersonaId?, basis: GrantBasis?, pass: ReturnPass, helloPrincipal: Principal?, admittedAtMs: Long): SeatOutcome.Admitted {
        val previousId = checkNotNull(departedMembers) { "only a host admits a return" }.take(holderOf(keyed.key, persona), admittedAtMs)
        logger.info { "room.admit.returning peer=${joinerPeerId.value} previous=${previousId?.value} recorded=${pass.grant != pass.presented}" }
        return admitNewMember(joinerPeerId, keyed, persona, basis, GrantIssuer.termsOf(pass.grant), admittedAtMs, helloPrincipal, ReturningMark(previousId))
            .also {
                // The device holds the good pass it presented, if any (#3711): not one only the host kept.
                it.burst.membership.lastSentNotAfter = pass.presented?.notAfter
                // And the host signed it [pass], so a departure before its Welcome's pass is signed
                // still leaves that one in the record, as a takeover's does (#3745).
                it.burst.membership.lastPass = pass.grant
            }
    }

    /**
     * Who the fabric attested [peerId]'s link as, or null when nothing did (#3750). An exchange reads it
     * once as its baseline, when the Hello opens the challenge ([challengeJoiner]), and both the
     * [AdmissionRequest.principal] and the admitted [Member.principal] are that one value. Every later
     * read only checks the id still reaches that link ([currentOnHelloLink]). The map-keyed roster
     * comes first (hub path:
     * `RoomHubSeam` / `Mesh` keys a principal per peer), then the single-value marker (2-peer relay
     * path: `Seam.withPrincipal`).
     */
    private fun attestedPrincipal(peerId: PeerId): Principal? =
        seam.attestedPrincipals?.value?.get(peerId) ?: seam.principal

    /**
     * **Under [lock].** Add [joinerPeerId] as a connected member with [identity] and [key], and enqueue
     * its roster `Welcome` on every other member's fan-out lane (#3630).
     *
     * That `Welcome` carries the [HostRosterEntry] this host signs for the member (#4123). Signing
     * suspends, so it is not done here: the member's own burst signs it ([sendAdmissionBurst]), and
     * the lanes take its place now and wait for [Membership.rosterWelcome] there. Every later burst
     * names the member with the same signed `Welcome`.
     *
     * The enqueue is in this section, the one that admits, and so before the suspending direct
     * `Welcome` to the joiner ([sendAdmissionBurst]). Whatever a later section decides about the new
     * member is then enqueued behind it on every lane: a `Paused` from its detector, or the `Farewell`
     * of its `Goodbye`. After the send, either could reach a bystander first. A `Paused` for a member
     * the bystander did not hold yet was dropped, and the `Welcome` then added the member as
     * connected. A `Farewell` was dropped the same way, and the `Welcome` then added a member that
     * had left: on a star the bystander has no heartbeat to it, so that ghost stays.
     *
     * The bystanders may now hear of the new member before the joiner hears its own `Welcome`. A
     * relayed frame from a bystander can then reach the joiner before the joiner holds that
     * bystander, and the joiner drops it (`origin-not-admitted`). That window was already open
     * before: the joiner learns the other members only from the burst's member `Welcome`s, which
     * followed the roster copy. It is now one send wider.
     *
     * [returning] rides the `Joined` this emits and the roster `Welcome` this enqueues (#3222), so the
     * host and every member present hear the same device return, ordered on each lane as the
     * `Welcome` is (#1781).
     *
     * [principal] becomes [Member.principal], and is required so each caller says where it comes from:
     * always the principal the exchange captured at its Hello ([PendingChallenges.Pending.principal]),
     * never a fresh read.
     *
     * [persona] becomes [Member.persona]: the persona the joiner's proof was judged valid for
     * ([judgePersona]), or, for a seat taken over under a new id, the persona the seat was admitted
     * as. It rides the roster `Welcome` this enqueues, so every member hears it.
     *
     * [passForm]'s [PassForm.basis] gives [Member.actingFor]: the person whose delegation to [persona] the
     * host found good in this exchange, or, for a seat taken over, the one the seat was admitted with. No
     * `Welcome` carries it, so only this host's roster names it (#4261).
     */
    private fun admitMember(
        joinerPeerId: PeerId,
        identity: MemberIdentity,
        key: DidKey,
        persona: PersonaId?,
        admittedAtMs: Long,
        terms: GrantTerms,
        passForm: PassForm,
        principal: Principal?,
        returning: ReturningMark? = null,
    ): SeatOutcome.Admitted {
        val member = Member(
            id = joinerPeerId,
            identity = identity,
            key = key,
            liveness = Liveness.Connected,
            principal = principal,
            persona = persona,
            actingFor = passForm.basis?.person,
        )
        val existing = admittedById.values.toList()
        addToRoster(member, returning)
        supersededIds.forget(joinerPeerId)
        // Minted in the SAME critical section that admits the member, keeping the invariant on
        // [memberships]. `closed`: addToRoster admitted nobody, so there is no member to name.
        val membership = Membership(newMembershipId(), admittedAtMs, terms, passForm)
        if (!closed) memberships[joinerPeerId] = membership
        // No-op once closed: addToRoster admitted nobody. The copy takes its place on every lane now,
        // in this section, and is sent once its burst has signed it (#4123).
        if (!closed) enqueueFanOut(joinerPeerId, membership.rosterFrame(), label = "Welcome")
        return SeatOutcome.Admitted(AdmissionBurst(member, existing, membership, returning))
    }

    /**
     * The `Welcome` that names [member] to the others: its roster copy, which names neither a Hello
     * nor a membership, since both are the joiner's business alone. The direct `Welcome` to the
     * joiner is a copy of it that adds them. A device let back in on its pass ([returning]) is marked
     * on it, and on the direct copy with it (#3222).
     */
    private fun rosterWelcome(member: Member, returning: ReturningMark? = null): AdmitMessage.Welcome = AdmitMessage.Welcome(
        assignedPeerId = member.id.value,
        displayName = member.identity.displayName,
        sessionId = member.identity.sessionId,
        key = member.key,
        deviceId = member.identity.deviceId,
        roomId = _roomId.value?.value,
        returnKind = returning?.let { ReturnKind.Returning },
        previousPeerId = returning?.previousId?.value,
        persona = member.persona?.value,
    )

    /**
     * **Host only; outside [lock].** Settle [membership]'s roster `Welcome` (#4123): [welcome] signed by
     * [signRosterWelcome] within [rosterSignBudget], unless another party settled it first, and the
     * outcome every party then shares. A timeout is a signing failure, the same one a lane or a burst
     * that gave up waiting records, so a slow signer cannot leave the members holding a seat its joiner
     * was refused, nor the other way round.
     */
    private suspend fun settleRosterWelcome(membership: Membership, welcome: AdmitMessage.Welcome, persona: PersonaId?): RosterSigning {
        if (!membership.rosterWelcome.isCompleted) {
            val outcome = withTimeoutOrNull(rosterSignBudget) {
                signRosterWelcome(welcome, persona)?.let(RosterSigning::Signed) ?: RosterSigning.Unsigned
            } ?: RosterSigning.Unsigned.also {
                logger.warn { "room.roster.sign-failed peer=${welcome.assignedPeerId}: no signature within $rosterSignBudget" }
            }
            membership.rosterWelcome.complete(outcome)
        }
        return membership.rosterWelcome.await()
    }

    /**
     * **Host only; outside [lock].** [membership]'s roster `Welcome` once its burst has settled it, for a
     * party that sends it but does not sign it: a lane, or a later burst naming the member. One that
     * waits [rosterSignBudget] in vain settles it [RosterSigning.Unsigned] itself, so a burst that
     * never ran cannot hold a lane for good, and its outcome is still the one everybody shares.
     */
    private suspend fun awaitRosterWelcome(membership: Membership): RosterSigning =
        withTimeoutOrNull(rosterSignBudget) { membership.rosterWelcome.await() } ?: run {
            membership.rosterWelcome.complete(RosterSigning.Unsigned)
            membership.rosterWelcome.await()
        }

    /**
     * How long a roster `Welcome`'s signature is waited for (#4123), by its signer and by everyone who
     * sends it. The fan-out send budget's length on a clock of its own, so a signer as slow as a wedged
     * link counts as failed, and signing never eats the time the send is given.
     */
    private val rosterSignBudget: Duration
        get() = fanOutSendBudget

    /**
     * **Host only; outside [lock].** [welcome], the roster `Welcome` naming a member admitted as
     * [persona] (`null` for its device), with this host's [HostRosterEntry] over it (#4123): this room,
     * this host's key, and every field a member writes into its roster entry. Signed from [welcome]
     * itself, so the signed fields and the sent ones cannot differ. `null` when signing fails, logged.
     */
    private suspend fun signRosterWelcome(welcome: AdmitMessage.Welcome, persona: PersonaId?): AdmitMessage.Welcome? = try {
        val entry = HostRosterEntry.sign(
            host = device.key,
            roomId = signedRoomId(),
            peerId = welcome.assignedPeerId,
            memberKey = welcome.key,
            memberPersona = persona,
            displayName = welcome.displayName,
            sessionId = welcome.sessionId,
            deviceId = welcome.deviceId,
            returning = welcome.returnKind == ReturnKind.Returning,
            previousPeerId = welcome.previousPeerId,
        )
        welcome.copy(rosterEntry = entry.wire)
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.warn(failure) { "room.roster.sign-failed peer=${welcome.assignedPeerId}: its roster copy is not sent" }
        null
    }

    /** A lane's frame for this membership's roster `Welcome`: encoded once signed, withheld otherwise. */
    private fun Membership.rosterFrame(): suspend () -> PendingFrame = {
        when (val outcome = awaitRosterWelcome(this)) {
            is RosterSigning.Signed -> PendingFrame.Ready(AdmitMessage.encode(outcome.welcome))
            RosterSigning.Unsigned -> PendingFrame.Withheld("unsigned")
            RosterSigning.Gone -> PendingFrame.Withheld("member-gone")
        }
    }

    /** **Under [lock].** [peerId]'s membership, which a held seat always has ([memberships]). */
    private fun membershipOf(peerId: PeerId): Membership =
        checkNotNull(memberships[peerId]) { "every admitted member has a membership" }

    /**
     * A fresh membership id: [MEMBERSHIP_ID_BYTES] bytes from [entropy] (the platform CSPRNG outside
     * kuilt's rigs), in hex. Opaque to the joiner, which only compares it, so it need be unique within
     * a host's life and nothing more; random rather than a counter so that a restarted host can never
     * repeat one an old process gave.
     */
    private fun newMembershipId(): String =
        entropy.nextBytes(MEMBERSHIP_ID_BYTES).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /**
     * Send a seated joiner what it needs, outside [lock]: its direct Welcome (marked [returnKind],
     * naming the Hello it [answers] and the membership), then a Welcome for each member it did not
     * know, then the host's own intro, which names the same Hello.
     *
     * The direct Welcome is the ONE frame that names the joiner's membership, and the one that
     * answers its Hello (#3215). Every other frame of the burst names the Hello too, but only to say
     * which burst it belongs to (#3615): a joiner drops a member Welcome or an intro from a burst
     * answering an older Hello, and takes the intro of the latest one as the end of its burst, never
     * as the answer.
     * These sends stay INLINE: they address the joiner, not the bystanders, so they share no
     * recipient with any queued fan-out and have no order to keep against one.
     *
     * The roster copy to the other members is not sent here. [admitMember] enqueues it on their
     * fan-out lanes in the section that admits, before this first suspends (#3630). A restored seat
     * sends no roster copy at all, since every other member already holds it.
     *
     * The direct Welcome carries the member's pass back in ([AdmitMessage.Welcome.grant], #3221),
     * issued here on its membership's terms, and its renewals start once the burst is sent
     * ([startGrantRenewals]). Every seating sends one: an admission, a restore and a takeover alike,
     * so a member's pass is always dated from its latest Welcome. A pass that fails to sign leaves
     * this Welcome without one, and the renewals start all the same.
     *
     * The direct Welcome also carries (personas Task 5.3)
     * [AdmitMessage.Welcome.hostWelcome], this host's signature over the exchange (ProVerif finding
     * F3), and, from a host acting as a persona, the persona statements that prove this host's key
     * valid for it now. They go here, after the joiner's proof verified, never on the challenge, so a
     * `Hello` gets no graph back. Every member Welcome and the intro carry neither; a member Welcome
     * carries the member's own [HostRosterEntry] instead (#4123). The intro names
     * the host's persona, which is how every member's roster comes to show it.
     *
     * It is signed here, over [signing]'s exchange, as version 2 (personas Task 5.5), since it signs the
     * membership, the return kind, the previous peer id and the pass this burst sends (spec § A9), and
     * none of them exists until the seat is decided and the pass issued. One that fails to sign sends
     * none of the burst: the joiner is refused with a retryable [RejectCode.HostFailed], and a
     * [freshSeat] — an admission or a takeover, which [admitMember] announced in the section that
     * seated it — is released again ([refuseUnsignedWelcome]).
     */
    private suspend fun sendAdmissionBurst(burst: AdmissionBurst, answers: ByteArray, returnKind: ReturnKind?, signing: WelcomeSigning, freshSeat: Boolean) {
        val member = burst.member
        val welcome = rosterWelcome(member, burst.returning)
        val attemptedAt = clock().toEpochMilliseconds()
        // Before the roster signature, so a departure while it is signed finds this pass (#3222).
        val issued = issueGrant(member.id, member.key, burst.membership)
        // A fresh seat's roster copy went on the other members' lanes when it was seated, and goes once
        // this signs it. Unsigned, no member holds the seat the joiner would be told it has (#4123). A
        // member that left meanwhile is sent its burst as before: its Farewell follows on every lane.
        if (freshSeat && settleRosterWelcome(burst.membership, welcome, member.persona) == RosterSigning.Unsigned) {
            return refuseUnsignedWelcome(burst, answers, freshSeat)
        }
        val grant = (issued as? PassIssue.Issued)?.grant?.wire
        val seated = welcome.copy(returnKind = returnKind ?: welcome.returnKind, answers = answers, membership = burst.membership.id, grant = grant)
        val hostWelcome = signWelcomeV2(member.id, signing, seated) ?: return refuseUnsignedWelcome(burst, answers, freshSeat)
        val direct = AdmitMessage.encode(seated.copy(hostWelcome = hostWelcome, hostPersonaStatements = device.personaStatements()))
        val directSent = runCatchingCancellable { seam.sendTo(member.id, direct) }.isSuccess

        for (existing in burst.existing) {
            // The member's own signed roster Welcome (#4123), naming the Hello the burst answers, as
            // the intro does, so a joiner can drop it when it arrives after the joiner has said a newer
            // Hello (#3615): an earlier burst's view of who is a member may be stale by then. A member
            // whose copy is unsigned is left out: no other member holds it either, and its own
            // admission is refused. So is one that has left, whose seat is gone.
            val signed = (rosterWelcomeOf(existing.id) as? RosterSigning.Signed)?.welcome ?: continue
            val existingWelcome = AdmitMessage.encode(signed.copy(roomId = null, answers = answers))
            runCatchingCancellable { seam.sendTo(member.id, existingWelcome) }
        }

        // The intro closes this burst, and names the Hello the burst answers, so a joiner can tell it
        // from a late intro of an earlier burst to the same joiner: bursts run outside the lock, so
        // two of them can interleave on its link (#3615). It carries no membership, so it is never
        // the answer to that Hello: only the direct Welcome, which names the joiner, is.
        val hostIntro = AdmitMessage.encode(
            AdmitMessage.Welcome(
                assignedPeerId = selfId.value,
                displayName = resolvedMemberName,
                sessionId = selfId.value,
                key = device.key.id,
                answers = answers,
                persona = device.persona?.value,
            ),
        )
        runCatchingCancellable { seam.sendTo(member.id, hostIntro) }
        if (directSent && issued is PassIssue.Issued) lock.withLock { burst.membership.lastSentNotAfter = issued.grant.notAfter }
        // Due a period after this pass was dated, not after the burst: a slow burst would otherwise
        // come off the floor the pass promises (#3709). A Welcome that went without a pass makes its
        // first try a retry's (#3711): a first admission holds no pass, and a restore, a takeover or
        // a return holds an older one, whose end the retries close in on ([Membership.lastSentNotAfter]).
        when (issued) {
            is PassIssue.Issued -> startGrantRenewals(member.id, member.key, burst.membership, anchorMs = issued.grant.issuedAt, retryFirst = false)
            PassIssue.Failed -> startGrantRenewals(member.id, member.key, burst.membership, anchorMs = attemptedAt, retryFirst = true)
            PassIssue.Withheld -> Unit
        }
    }

    /**
     * **Host only; outside [lock].** [peerId]'s roster `Welcome` ([Membership.rosterWelcome]) once its
     * burst has settled it, or [RosterSigning.Gone] when [peerId] holds no seat now.
     */
    private suspend fun rosterWelcomeOf(peerId: PeerId): RosterSigning {
        val membership = lock.withLock { memberships[peerId] } ?: return RosterSigning.Gone
        return awaitRosterWelcome(membership)
    }

    /**
     * A joiner's version-2 `Welcome` could not be signed once its seat was decided
     * ([sendAdmissionBurst]): refuse it with a retryable [RejectCode.HostFailed] answering its Hello. A
     * joiner says its first Hello once, so an unanswered one would end its join for good.
     *
     * A [freshSeat] was announced to the other members in the section that seated it, so it is released
     * again, as a `Goodbye` would release it: they hear the `Farewell` before the joiner hears the
     * refusal, and a later Hello finds no seat to restore. The pass this admission issued stays the
     * departure's ([detachMember], Decided 34), so a retry comes back on it, unvetted, as the device the
     * policy already admitted. Only while the seat is still this admission's: a newer one under the id
     * is not this exchange's to release. A restored seat was the joiner's before this exchange, and
     * stays held for its next Hello.
     */
    private suspend fun refuseUnsignedWelcome(burst: AdmissionBurst, answers: ByteArray, freshSeat: Boolean) {
        val id = burst.member.id
        if (freshSeat) {
            lock.withLock {
                if (memberships[id] !== burst.membership) {
                    null
                } else {
                    propagateFarewell(id)
                    detachMember(id, LeaveReason.Error(UNSIGNED_WELCOME))
                }
            }?.close()
        }
        val reject = AdmitMessage.Reject(UNSIGNED_WELCOME, RejectCode.HostFailed, answers)
        runCatchingCancellable { seam.sendTo(id, AdmitMessage.encode(reject)) }
            .onFailure { logger.debug { "room.welcome.refusal-unsent peer=${id.value}: $it" } }
    }

    /**
     * The exchange the direct `Welcome` is signed over (personas Tasks 5.3 and 5.5), which [handleProof]
     * carries to [sendAdmissionBurst]: [keyed]'s Hello, the [joinerPersona] it was judged valid for
     * (`null` for a device), and the [hostNonce] it answered.
     */
    private class WelcomeSigning(val keyed: KeyedHello, val joinerPersona: PersonaId?, val hostNonce: ByteArray)

    /**
     * **Host only; outside [lock].** The version-2 [HostWelcome] for [signing]'s exchange (spec § A9):
     * this room, this host's key and persona, the joiner's key and persona, both nonces, then what the
     * direct [welcome] carries beside it — its membership, its
     * return kind ([KeyAdmission.signedByte]), the previous peer id it names, and the pass on it, by
     * digest. Signed from [welcome] itself, so the signed fields and the sent ones cannot differ.
     * `null` when signing fails, logged.
     */
    private suspend fun signWelcomeV2(peerId: PeerId, signing: WelcomeSigning, welcome: AdmitMessage.Welcome): ByteArray? = try {
        HostWelcome.sign(
            host = device.key,
            roomId = signedRoomId(),
            joinerKey = signing.keyed.key,
            hostPersona = device.persona,
            joinerPersona = signing.joinerPersona,
            joinerNonce = signing.keyed.joinerNonce,
            hostNonce = signing.hostNonce,
            membership = welcome.membership,
            returnKind = KeyAdmission.signedByte(welcome.returnKind),
            previousPeerId = welcome.previousPeerId,
            grant = welcome.grant,
        ).wire
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.warn(failure) { "room.welcome.sign-failed-after-seating peer=${peerId.value}: the direct Welcome is not sent" }
        null
    }

    /** What [issueGrant] made of one membership's pass. */
    private sealed interface PassIssue {
        /** Signed: send it. */
        class Issued(val grant: Grant) : PassIssue

        /**
         * None is owed, now or later: the membership's device was revoked after it was admitted
         * ([GrantIssuer.mayIssue], Decided 14).
         */
        data object Withheld : PassIssue

        /** Owed, but signing failed on this platform: logged, and tried again after a retry's wait (#3711). */
        data object Failed : PassIssue
    }

    /**
     * **Host only; outside [lock].** The pass the membership of the device with [key] is to be issued
     * now (#3221), in its [PassForm]: as this host's key or persona, to the key or the member's persona
     * (personas Task 5.5). A failure to sign is logged here and answered [PassIssue.Failed], so the
     * Welcome goes without a pass rather than unsent.
     *
     * Withheld when the member was revoked after it was admitted, by its key or its persona
     * ([memberCutoff]).
     *
     * **A pass to a member admitted as a persona pins that persona first**, until the pass's
     * [Grant.notAfter] ([PersonaCache.recordPassIssuedTo], #4159), whichever subject it names, so the
     * host's cache never evicts it, nor any news it heard for it, while the pass may come back
     * (#4101, I3). Once the persona's last pass has run out the pin lapses, and the entry is evicted
     * like any other unless a standing revocation or a tombstone keeps it. Without the pin, a laptop
     * admitted as the persona and later revoked could, once the revocation was evicted, come back on
     * its pass with stale statements proving it valid against an empty entry. A pin that cannot be
     * written is [PassIssue.Failed], and no pass is signed without it.
     */
    private suspend fun issueGrant(peerId: PeerId, key: DidKey, membership: Membership): PassIssue {
        val terms = membership.terms
        val form = membership.passForm
        val cutoff = memberCutoff(key, form.persona)
        if (!GrantIssuer.mayIssue(membership.admittedAtMs, cutoff)) {
            logger.info { "room.grant.withheld peer=${peerId.value}: its device was revoked after it was admitted" }
            return PassIssue.Withheld
        }
        val grant = try {
            val issuedAt = clock().toEpochMilliseconds()
            val notAfter = terms.notAfter(issuedAt)
            form.persona?.let { hostPersonas().recordPassIssuedTo(it, notAfter) }
            if (form.authority is GrantAuthority.Persona) cacheOwnPersona(issuedAt)?.let { hostPersonas().recordPassIssuedTo(it, notAfter) }
            GrantIssuer.issue(device.key, form.authority, form.subject, terms, signedRoomId(), issuedAt, entropy.nextBytes(Grant.ID_SIZE), form.basis)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.grant.issue-failed peer=${peerId.value}" }
            return PassIssue.Failed
        }
        // Before it is sent, so a departure after the send finds it (#3222), and a send the link then
        // loses leaves the host holding the pass the device never got (Decided 34, #3745). A departure
        // between the signing and this write keeps the previous pass, which ends earlier: the record is
        // forgotten sooner than it might be, never kept past a pass the host signed.
        lock.withLock { membership.lastPass = grant }
        return PassIssue.Issued(grant)
    }

    /**
     * **Host only.** Renew [peerId]'s pass every half of its [membership]'s term, a third of the pass's
     * life, from now on (#3221; [GrantIssuer.PERIODS_PER_PASS], #3709), replacing any renewals an
     * earlier Welcome to it started. Nothing for a term that never ends
     * ([GrantIssuer.refreshPeriodMillis]), and nothing when [membership] is no longer the one [peerId]
     * holds: it left, or a newer admission holds the id, while the burst was sent. The first renewal is
     * due a period after [anchorMs], when the Welcome's pass was dated (or its signing tried).
     */
    private fun startGrantRenewals(peerId: PeerId, subject: DidKey, membership: Membership, anchorMs: Long, retryFirst: Boolean) {
        val terms = membership.terms
        val periodMs = GrantIssuer.refreshPeriodMillis(terms) ?: return
        val membershipId = membership.id
        lock.withLock {
            if (closed || memberships[peerId]?.id != membershipId) return
            grantRenewals.remove(peerId)?.cancel()
            grantRenewals[peerId] = scope.launch { renewGrants(peerId, subject, membership, periodMs, anchorMs, retryFirst) }
        }
    }

    /**
     * **Host only.** One membership's renewal loop: every [periodMs], a fresh pass on its direct lane as
     * an [AdmitMessage.GrantRenewal], while the member is [Liveness.Connected] (#3221).
     *
     * Each renewal is due [periodMs] after the last pass was **dated** ([anchorMs] at first), on the
     * room's clock, not [periodMs] after the loop last woke. The pass is dated before it is signed and
     * sent, so a loop that slept a whole period after waking would add the signing, the sending and a
     * slow admission burst to every gap, and each millisecond of that would come off the floor
     * (#3709). The wait is clamped to `0..periodMs`, so a clock stepped back never stalls a renewal
     * for longer than a period.
     *
     * A renewal that falls due while the host holds the member as partitioned waits for the member's
     * next contact and goes then, so the member gets nothing while it is away. The pass it holds runs
     * out at most one and a half terms after its last contact and, if the last renewal reached it, at
     * least a whole term after. A renewal that fails to sign or to send is tried again
     * ([GrantIssuer.retryDelayMillis], #3711): first a second later, the wait doubling up to the
     * period, and never more than a quarter of the time left on the pass the device is known to hold
     * ([Membership.lastSentNotAfter]), though not under a quarter second, so the tries close up as
     * that pass nears its end. A renewal whose frame was sent but lost on the link is not tried again:
     * the host signed it, so [detachMember] keeps it when the membership leaves and [returnPass] lets
     * the device back in on it (Decided 34, #3745), and the floor holds while the host remembers that. One loop per membership, so one chain of
     * retries per member. It stops for good when the membership ends — [detachMember] cancels it,
     * including when a partitioned seat's hold runs out — and when the device is revoked after this
     * membership's admission (Decided 14, R2(i)): a revoked present member keeps its seat (Decided 12)
     * but its pass runs out.
     *
     * A `CancellationException` out of `sendTo` would end the loop, since `runCatchingCancellable`
     * rethrows it; the `Seam` contract forbids `sendTo` to mint one, so only the loop's own
     * cancellation does. [retryFirst] makes the first try a retry's, a second after [anchorMs], for a
     * Welcome whose pass failed to sign, and counts that failure, so the waits run 1, 2, 4 s as after
     * any other.
     */
    private suspend fun renewGrants(
        peerId: PeerId,
        subject: DidKey,
        membership: Membership,
        periodMs: Long,
        anchorMs: Long,
        retryFirst: Boolean,
    ) {
        // When the last pass was dated, which the next renewal is due a period after (#3709), and how
        // many tries have failed since the last that went (#3711). One loop per membership, so one
        // chain of retries per member.
        var datedAt = anchorMs
        var failures = if (retryFirst) 1 else 0
        var waitMs = if (retryFirst) retryWait(0, membership, periodMs) else scheduledWait(datedAt, periodMs)
        while (true) {
            delay(waitMs)
            // Until the member is connected again, or gone; a gone member's loop is cancelled anyway.
            _roster.first { roster -> roster.none { it.id == peerId && it.liveness != Liveness.Connected } }
            if (lock.withLock { memberships[peerId]?.id != membership.id }) return
            val sent = when (val issued = issueGrant(peerId, subject, membership)) {
                is PassIssue.Issued -> {
                    datedAt = issued.grant.issuedAt
                    runCatchingCancellable { seam.sendTo(peerId, AdmitMessage.encode(AdmitMessage.GrantRenewal(issued.grant.wire))) }
                        .onFailure { logger.debug { "room.grant.renewal-unsent peer=${peerId.value}: $it" } }
                        .isSuccess
                        .also { if (it) lock.withLock { membership.lastSentNotAfter = issued.grant.notAfter } }
                }
                PassIssue.Withheld -> {
                    logger.info { "room.grant.renewals-stopped peer=${peerId.value}" }
                    return
                }
                PassIssue.Failed -> false
            }
            if (sent) {
                failures = 0
                waitMs = scheduledWait(datedAt, periodMs)
            } else {
                waitMs = retryWait(failures, membership, periodMs)
                failures++
                logger.debug { "room.grant.renewal-retry peer=${peerId.value} in=${waitMs}ms failures=$failures" }
            }
        }
    }

    /**
     * How long until the renewal due [periodMs] after a pass dated [datedAt], on the room's clock,
     * clamped to `0..periodMs` so a clock stepped back never stalls a renewal past a period.
     */
    private fun scheduledWait(datedAt: Long, periodMs: Long): Long =
        (datedAt + periodMs - clock().toEpochMilliseconds()).coerceIn(0L, periodMs)

    /** [GrantIssuer.retryDelayMillis] on this room's clock, closing in on the end of [membership]'s last pass sent. */
    private fun retryWait(retry: Int, membership: Membership, periodMs: Long): Long =
        GrantIssuer.retryDelayMillis(retry, clock().toEpochMilliseconds(), lock.withLock { membership.lastSentNotAfter }, periodMs)

    /** The first admission's Hello, broadcast: this joiner does not know its host yet. */
    private suspend fun sendHello() {
        val hello = lock.withLock { newHello() }
        runCatchingCancellable { seam.broadcast(AdmitMessage.encode(hello)) }
    }

    /**
     * **Joiner only; under [lock].** A Hello with a fresh joiner nonce, which becomes
     * [latestHelloNonce] here — before the Hello goes, so the challenge answering it, and the
     * `Welcome` or `Reject` that answers the Hello, always find it (#3211, #3215).
     */
    private fun newHello(): AdmitMessage.Hello {
        val hello = AdmitMessage.Hello(
            displayName = resolvedMemberName,
            sessionId = selfId.value,
            deviceId = deviceId,
            targetRoom = roomKey,
            protocolVersion = ProtocolVersion.CURRENT,
            key = device.key.id,
            // Fresh on every Hello, from [entropy] (the platform CSPRNG outside kuilt's rigs): the
            // challenge built over it is single-use only if the nonce is never reused (#3210).
            joinerNonce = entropy.nextBytes(AdmitMessage.Hello.JOINER_NONCE_SIZE),
        )
        latestHelloNonce = hello.joinerNonce
        // A new Hello starts a new count of who the host names, and a burst that never closed is
        // not closed by a later one's intro.
        namedSinceHello.clear()
        rosterRebuildPending = false
        return hello
    }

    /**
     * **Host only.** Open a challenge for [sender]'s Hello, then sign it and send it (#3211).
     *
     * The entry is opened here, synchronously in frame order, and only the signing runs on a launched
     * coroutine. Opening inside the launch would let two Hellos from one sender open out of order, so
     * the table could hold the older nonce while the joiner answers the newer challenge, and its honest
     * proof would be refused.
     */
    private fun challengeJoiner(sender: PeerId, keyed: KeyedHello) {
        val hostNonce = entropy.nextBytes(AdmitMessage.Hello.JOINER_NONCE_SIZE)
        // Read here, in frame order with the Hello: the link the whole exchange is about (#3773's
        // review). Read any later, a hub that re-registered the id meanwhile would name another link.
        // It is still a roster read, made after the hub delivered the Hello into the spool, so a link
        // that took the id between that delivery and here is the one it names. On a mux hub the Hello's
        // link must have ended for that (#3790). Only a principal stamped on the frame itself closes
        // it (#3808).
        val helloPrincipal = attestedPrincipal(sender)
        val generation = pendingChallenges.open(sender, keyed, hostNonce, clock() + admitTimeout, principal = helloPrincipal)
        scope.launch { sendChallenge(sender, keyed, hostNonce, generation, helloPrincipal) }
    }

    /**
     * Sign and send the challenge [challengeJoiner] opened. A host that cannot sign — a platform key
     * whose provider fails, a room id a layout cannot carry — refuses the joiner with a retryable
     * `Reject` and retires the entry. The failure is never let out of this launched coroutine: on
     * Kotlin/Native an escaped throw aborts the process, and the joiner would hear nothing.
     *
     * Both answers go only to the link that said Hello, attested as [helloPrincipal] (#3810). The
     * signing runs after the Hello, on a launched coroutine and through the platform's provider, so a
     * second link can take the id over first. The refusal is sent through [refuseOnHelloLink], as
     * every other refusal is. The challenge is sent only while [stillOnHelloLink] holds, and otherwise
     * the exchange ends: it names the first joiner's nonce, under the host's signature, and nothing
     * the second link could answer it with would be about its own Hello.
     */
    private suspend fun sendChallenge(sender: PeerId, keyed: KeyedHello, hostNonce: ByteArray, generation: Long, helloPrincipal: Principal?) {
        val statement = try {
            // The Hello gate refused a Hello whose target cannot be echoed, so this always has a form.
            val form = checkNotNull(KeyAdmission.challengeForm(keyed.hello, roomKey)) { "the Hello gate lets through only a Hello it can challenge" }
            KeyAdmission.signChallenge(device.key, device.persona, form, signedRoomId(), selfId, sender, keyed.joinerNonce, hostNonce)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.challenge.sign-failed peer=${sender.value}" }
            return refuseOnHelloLink(sender, keyed, generation, helloPrincipal, "host-failed: the host could not sign its challenge", RejectCode.HostFailed)
        }
        if (!lock.withLock { stillOnHelloLink(sender, generation, helloPrincipal) }) return
        runCatchingCancellable { seam.sendTo(sender, AdmitMessage.encode(AdmitMessage.Challenge(statement))) }
            .onFailure { logger.debug { "room.challenge.send-failed peer=${sender.value}: $it" } }
    }

    /**
     * The room id a host's challenge names and its proofs must sign: the id it was constructed with,
     * which construction refuses to leave null for a host. **Host only.**
     */
    private fun signedRoomId(): String = checkNotNull(constructedRoomId) { "only a host signs a room id" }.value

    /**
     * **Host only.** Check [sender]'s proof against [pending], the challenge it answers, and admit on
     * a valid one (#3211).
     *
     * - **Nothing pending** — never opened, expired, dropped, or already taken by a proof whose check
     *   is in flight — never reaches here: the frame dispatch drops it silently. A refusal would be
     *   terminal for a joiner whose first proof is about to admit it.
     * - **A proof that fails any check** is refused with [RejectCode.BadProof], unless a newer Hello
     *   from the same sender has replaced the challenge meanwhile, which a refusal of the old one must
     *   not kill.
     * - **A check that cannot run** (the platform's provider fails) is refused retryably.
     *
     * Every refusal carries the Hello's nonce, so each is sent only while the id still reaches the
     * link that said Hello ([retireOnHelloLink], #3796). A link that took the id over while the proof
     * or a pass was checked is sent nothing, and the exchange ends.
     *
     * The proof is checked under the key the Hello named, in this room's own scheme, so a room on
     * P-256 checks with ECDSA whatever a joiner sends.
     */
    private suspend fun handleProof(sender: PeerId, msg: AdmitMessage.Proof, pending: PendingChallenges.Pending) {
        val fault = try {
            KeyAdmission.checkProof(
                statement = msg.statement,
                pending = pending,
                roomId = signedRoomId(),
                hostKey = device.key.id,
                hostPersona = device.persona,
                hostPeerId = selfId,
                sender = sender,
                scheme = device.scheme,
            )
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.proof.check-failed peer=${sender.value}" }
            return refuseOnHelloLink(sender, pending, "host-failed: the host could not check the proof", RejectCode.HostFailed)
        }
        if (fault != null) {
            logger.info { "room.proof.refused peer=${sender.value} fault=$fault" }
            return refuseOnHelloLink(sender, pending, "bad-proof: $fault", RejectCode.BadProof)
        }
        val standing = when (val judged = judgePersona(sender, msg, pending)) {
            KeyAdmission.PersonaJudgement.AsDevice -> PersonaStanding.AsDevice
            is KeyAdmission.PersonaJudgement.Proven -> PersonaStanding.Proven(judged.claim, judged.against)
            KeyAdmission.PersonaJudgement.TooLarge -> {
                logger.info { "room.proof.too-large peer=${sender.value} statements=${msg.personaStatements.size}" }
                return refuseOnHelloLink(sender, pending, "proof-too-large: over ${KeyAdmission.MAX_PERSONA_PROOF_BYTES} bytes of persona statements", RejectCode.ProofTooLarge)
            }
            is KeyAdmission.PersonaJudgement.Unproven -> {
                logger.info { "room.proof.persona-unproven peer=${sender.value} statements=${msg.personaStatements.size}" }
                refuseOnHelloLink(sender, pending, PERSONA_UNPROVEN, RejectCode.PersonaUnproven)
                // Refused, and judged: the news in what it showed is kept all the same.
                judged.claim?.let { rememberPersona(sender, it, admitted = false) }
                return
            }
            is KeyAdmission.PersonaJudgement.UnsupportedAlgorithm -> {
                // Spec § Crypto agility A1: a statement this build cannot read is said so, not dressed
                // as an unproven persona. What it could read is news all the same.
                logger.info { "room.proof.unsupported-algorithm peer=${sender.value} persona=${judged.claim.persona.value}" }
                refuseOnHelloLink(sender, pending, UNSUPPORTED_ALGORITHM, RejectCode.UnsupportedAlgorithm)
                rememberPersona(sender, judged.claim, admitted = false)
                return
            }
            null -> return refuseOnHelloLink(sender, pending, "host-failed: the host could not check the persona", RejectCode.HostFailed)
        }
        // Judged, and not yet decided: the news it carries goes in now, so a revocation it brings
        // refuses the revoked device while this joiner waits on the policy (ProVerif finding F5). The
        // rest of what it showed goes in whole only once it is admitted ([seatProvenJoiner]).
        if (standing is PersonaStanding.Proven) rememberPersona(sender, standing.claim, admitted = false)
        val persona = (standing as? PersonaStanding.Proven)?.claim?.persona
        // The list goes in now for the same reason: an agent it revokes is refused its person's name
        // while this joiner waits on the policy (#4261).
        val unheard = (standing as? PersonaStanding.Proven)?.let { proven -> msg.revocations?.takeIf { hear(sender, it, proven.claim) == HearOutcome.NotCached } }
        // The Welcome is signed as version 2, which signs what only seating decides, so it is signed
        // then (personas Task 5.5), over this exchange.
        val signing = WelcomeSigning(pending.keyed, persona, pending.hostNonce)
        val seated = if (standing is PersonaStanding.Proven) {
            val delegation = try {
                judgeDelegation(sender, msg, standing.claim)
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logger.warn(failure) { "room.delegation.check-failed peer=${sender.value}" }
                return refuseOnHelloLink(sender, pending, DELEGATION_UNCHECKED, RejectCode.HostFailed)
            }
            PersonaStanding.Proven(standing.claim, standing.against, delegation, unheard)
        } else {
            standing
        }
        val pass = when (val checked = returnPass(sender, msg.grants, pending.keyed.key, persona, seated.basis)) {
            is PassCheck.Good -> checked.pass
            PassCheck.None -> null
            PassCheck.CheckFailed -> return refuseOnHelloLink(sender, pending, "host-failed: the host could not check a pass", RejectCode.HostFailed)
        }
        seatProvenJoiner(sender, pending.keyed, seated, pending.generation, pending.deadline, pass, pending.principal, signing)
    }

    /**
     * **Host only.** [KeyAdmission.judgePersona] on [msg], whose proof has passed [KeyAdmission.checkProof]:
     * the persona its key is proven valid for, or why not, judged on the statements beside it and on
     * what [HostAdmission.personas] holds of that persona now. `null` when the check could not run on
     * this platform, logged, which the caller refuses retryably, as it does a proof it cannot check.
     *
     * Judged here, when the Proof arrives, and nothing remembered from the Hello counts, so a
     * revocation the cache took in between refuses the proof (ProVerif finding F5). The cache is read
     * again when the seat is decided ([settleSeat]), and a proof judged against an entry that has
     * changed since is judged again ([rejudge]).
     */
    private suspend fun judgePersona(sender: PeerId, msg: AdmitMessage.Proof, pending: PendingChallenges.Pending): KeyAdmission.PersonaJudgement? =
        try {
            KeyAdmission.judgePersona(msg.statement, pending.keyed.key, msg.personaStatements, device.scheme, known = hostPersonas()::graph)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.proof.persona-check-failed peer=${sender.value}" }
            null
        }

    /** **Host only.** The host's persona cache, [HostAdmission.personas]. */
    private fun hostPersonas(): PersonaCache = checkNotNull(admission) { "only a host keeps a persona cache" }.personas

    /**
     * **Host only.** The delegation [msg] shows (#4261), judged for the joiner [claim] proved, or `null`
     * for none that holds: none shown, one that does not decode, or any verdict but
     * [DelegationVerdict.Valid], logged. The joiner is then a persona acting for nobody, and refused for
     * nothing: someone on the path can remove a delegation, so its absence proves nothing either.
     *
     * Judged here, outside [lock], since it checks signatures; [settlePersona] asks under the lock
     * whether it still stands (ProVerif finding F5's rule for a revocation).
     *
     * @throws IllegalStateException when this device's scheme cannot run on this platform at all.
     */
    private suspend fun judgeDelegation(sender: PeerId, msg: AdmitMessage.Proof, claim: KeyAdmission.PersonaClaim): DelegationStanding? {
        val wire = msg.delegation ?: return null
        val delegation = Delegation.decode(wire)
        if (delegation == null) {
            logger.info { "room.delegation.undecodable peer=${sender.value}" }
            return null
        }
        return judgeDelegation(sender, delegation, msg.delegationStatements.mapNotNull(PersonaStatement::decode), claim)
    }

    private suspend fun judgeDelegation(
        sender: PeerId,
        delegation: Delegation,
        personStatements: List<PersonaStatement>,
        claim: KeyAdmission.PersonaClaim,
    ): DelegationStanding? {
        val judgement = checkNotNull(delegationTrust) { "only a host checks a delegation" }.judge(
            delegation = delegation,
            presenter = GrantPresenter.PersonaKey(claim.key, claim.persona),
            personStatements = personStatements,
            agentStatements = claim.statements,
            // The room itself asks for nothing: the verdict names every scope, and the app decides on them.
            scopes = emptySet(),
            now = clock().toEpochMilliseconds(),
        )
        val valid = judgement.verdict as? DelegationVerdict.Valid
        if (valid == null) {
            logger.info { "room.delegation.not-good peer=${sender.value} agent=${claim.persona.value} verdict=${judgement.verdict}" }
            return null
        }
        return DelegationStanding(personStatements, judgement, valid)
    }

    /**
     * **Host only.** Merge [list], the revocation list [sender] showed, into [HostAdmission.personas]
     * (#4261), carried by the persona [claim] proved. Only a list of that same persona makes it heard;
     * anyone else's still merges ([PersonaCache.hear]). `null` when the merge threw, logged: the
     * person's next admission carries the list again.
     */
    private suspend fun hear(sender: PeerId, list: ByteArray, claim: KeyAdmission.PersonaClaim): HearOutcome? {
        val outcome = try {
            hostPersonas().hear(list, GrantPresenter.PersonaKey(claim.key, claim.persona), claim.statements)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.revocations.hear-failed peer=${sender.value} persona=${claim.persona.value}" }
            return null
        }
        logger.debug { "room.revocations.heard peer=${sender.value} persona=${claim.persona.value} outcome=$outcome" }
        return outcome
    }

    /**
     * **Host only.** [standing] judged again, against what [HostAdmission.personas] holds now:
     * [settleSeat] found something it was judged against has changed. Its persona first, then the
     * delegation beside it, which is dropped when it no longer holds. Refused retryably when a check
     * cannot run, as the first judgement is.
     */
    private suspend fun rejudge(joinerPeerId: PeerId, standing: PersonaStanding.Proven): PersonaStanding {
        val claim = standing.claim
        val judged = try {
            KeyAdmission.judgeClaim(claim, hostPersonas().graph(claim.persona), device.scheme)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.proof.persona-recheck-failed peer=${joinerPeerId.value}" }
            return PersonaStanding.Refused("host-failed: the host could not check the persona", RejectCode.HostFailed)
        }
        if (judged !is KeyAdmission.PersonaJudgement.Proven) {
            logger.info { "room.proof.persona-unproven-on-recheck peer=${joinerPeerId.value} persona=${claim.persona.value}" }
            return PersonaStanding.Refused(PERSONA_UNPROVEN, RejectCode.PersonaUnproven)
        }
        val delegation = try {
            standing.delegation?.let { held ->
                val again = judgeDelegation(joinerPeerId, held.judgement.delegation, held.personStatements, claim)
                if (held.pinned) again?.pinned() else again
            }
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.delegation.recheck-failed peer=${joinerPeerId.value}" }
            return PersonaStanding.Refused(DELEGATION_UNCHECKED, RejectCode.HostFailed)
        }
        return PersonaStanding.Proven(judged.claim, judged.against, delegation, standing.unheard)
    }

    /**
     * **Host only.** Merge what [sender]'s proof showed about its persona, [claim], into
     * [HostAdmission.personas], once the host has judged it: whole when [admitted], and otherwise only
     * the revocations and retirements that stand ([PersonaCache.merge]). A proven joiner's news goes in
     * before it is decided, and the rest once it is seated ([rememberAdmitted]); a refused one's news
     * alone. Only statements about the
     * persona the signed proof names are offered, and the cache checks every signature again, so a
     * statement that does not verify or link to that persona is never cached.
     *
     * A fork among them is evidence, kept by the cache and logged here; it removes no key. A merge that
     * throws (a store write, a scheme that cannot run) is logged, and changes nothing: the next joiner
     * of the persona carries the same news.
     */
    private suspend fun rememberPersona(sender: PeerId, claim: KeyAdmission.PersonaClaim, admitted: Boolean) {
        val merged = try {
            hostPersonas().merge(claim.persona, claim.statements, presenterAdmitted = admitted, now = clock().toEpochMilliseconds())
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.persona.merge-failed peer=${sender.value} persona=${claim.persona.value}" }
            return
        }
        val forks = merged?.newForks.orEmpty()
        if (forks.isNotEmpty()) {
            logger.warn { "room.persona.fork peer=${sender.value} persona=${claim.persona.value} keys=${forks.joinToString { it.key.value }}" }
        }
    }

    /**
     * **Host only.** A joiner [seatProvenJoiner] has just seated, restored or let take a seat over,
     * as the persona [standing] proves: what it showed goes into [HostAdmission.personas] whole, and
     * the persona becomes the most recently admitted. After its burst, not before: this merge always
     * commits, which on a durable cache is a write of the whole cache and a fresh check of every
     * signature under the cache's one lock, and the joiner's `Welcome` should not wait behind it or
     * behind other admissions' writes. Nothing safety-critical waits for it: the joiner's news (its
     * revocations and retirements) went in before it was decided ([handleProof]), so a key this
     * joiner showed revoked is refused whether or not this merge has run yet.
     */
    private suspend fun rememberAdmitted(joinerPeerId: PeerId, standing: PersonaStanding) {
        if (standing !is PersonaStanding.Proven) return
        rememberPersona(joinerPeerId, standing.claim, admitted = true)
        // The persona has an entry now, so a list a first visit brought has somewhere to go.
        standing.unheard?.let { hear(joinerPeerId, it, standing.claim) }
    }

    /**
     * **Host only.** Pin the person [delegation] names in [HostAdmission.personas] until the delegation
     * runs out, and merge the person's news it came with, before the room seats the agent on it ([pinFirst],
     * #4261). So a revocation or a retirement of the person this host hears from then on is kept, though the
     * person never joined. Outside [lock], since the cache may write to disk; the seat is then decided again,
     * and the delegation judged again if the merge changed what it was judged on.
     *
     * A pin that throws refuses the joiner, retryably: a host that cannot keep the person's revocations must
     * not seat an agent on their word.
     */
    private suspend fun pinPerson(joinerPeerId: PeerId, standing: PersonaStanding.Proven, delegation: DelegationStanding): PersonaStanding {
        val person = delegation.valid.person
        try {
            val now = clock().toEpochMilliseconds()
            hostPersonas().recordDelegationFrom(person, delegation.judgement.delegation.notAfter, now)
            hostPersonas().merge(person, delegation.personStatements, presenterAdmitted = false, now = now)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.delegation.pin-failed peer=${joinerPeerId.value} person=${person.value}" }
            return PersonaStanding.Refused(DELEGATION_UNCHECKED, RejectCode.HostFailed)
        }
        return PersonaStanding.Proven(standing.claim, standing.against, delegation.pinned(), standing.unheard)
    }

    /**
     * The pass a proven joiner may come back on when its key holds no seat (#3222, #3745). [grant]
     * decides, and its terms are carried forward. [presented] is the good pass the joiner presented
     * itself, if it presented one: the pass the device is known to hold. When [grant] is not
     * [presented], the host is letting the device in on the last pass it signed that key, which its
     * departed record kept and the device may never have got (Decided 34).
     */
    private class ReturnPass(val grant: Grant, val presented: Grant?)

    /** What [returnPass] made of a Proof's passes and the host's own record of the key. */
    private sealed interface PassCheck {
        /** [pass] is good here and now: the device may come back on it unvetted. */
        class Good(val pass: ReturnPass) : PassCheck

        /** None is good, or there is none: the device is decided as if it had none. */
        data object None : PassCheck

        /** A check could not run on this platform: the host failed, and says so. */
        data object CheckFailed : PassCheck
    }

    /**
     * **Host only.** The pass the joiner that proved [key], as [persona] (`null` for its device), may
     * come back on without vetting (#3222, #3745): the best good one of those it presented
     * ([presentedPass]), or the last pass this host signed its holder while a membership of it was
     * here, which its departed record keeps ([departedMembers], Decided 34). The holder is the persona
     * when the joiner proved one, so a pass the host signed another device of the persona is found too
     * (personas Task 5.5). That one is checked by [trustFor] exactly as a presented one is, revocation
     * and expiry included, and only for the presenter the Proof just proved: the record is no use to
     * anyone without that key, or one the persona holds valid, and it never lengthens a pass, since
     * the host signed it already. Before any check, a host acting as a persona puts its own graph in
     * its cache ([cacheOwnPersona]); a failure there is [PassCheck.CheckFailed]. When
     * both are good, the more generous wins ([GrantIssuer.mostGenerous]), and on a tie the one that
     * runs out later. A check that throws is the host's failure ([PassCheck.CheckFailed]), as for a
     * presented pass.
     *
     * [basis] is the good delegation the Proof showed, if any (#4261). Only a pass given on that one, or,
     * with none shown, one given to the joiner as itself, is considered, presented or recorded: any other
     * joiner is one the policy has not vetted, and it is asked.
     *
     * The record is read under [lock] and checked outside it: the check suspends, and the pass read is
     * an immutable value, so another exchange taking the record meanwhile changes nothing it decides.
     * The seat decision reads its revocation and end again under the lock that decides.
     */
    private suspend fun returnPass(sender: PeerId, grants: List<ByteArray>, key: DidKey, persona: PersonaId?, basis: GrantBasis?): PassCheck {
        if (!ownPersonaCachedOrLogged(sender)) return PassCheck.CheckFailed
        val presenter = persona?.let { GrantPresenter.PersonaKey(key, it) } ?: GrantPresenter.Key(key)
        val presented = when (val checked = presentedPass(sender, grants, presenter, basis)) {
            is PassCheck.Good -> checked.pass.grant
            PassCheck.None -> null
            PassCheck.CheckFailed -> return PassCheck.CheckFailed
        }
        val now = clock().toEpochMilliseconds()
        // The same pass the joiner presented is checked already, and costs no second signature check.
        val departed = checkNotNull(departedMembers) { "only a host checks a pass" }
        val recorded = lock.withLock { departed.pass(holderOf(key, persona), now) }?.takeIf { it != presented && it.basis == basis }?.let { kept ->
            when (val verdict = verifyOrNull(sender, kept, presenter, now, basis) ?: return PassCheck.CheckFailed) {
                GrantVerdict.Valid -> kept
                else -> {
                    logger.info { "room.pass.recorded-ignored peer=${sender.value} verdict=$verdict" }
                    null
                }
            }
        }
        val grant = when {
            recorded == null -> presented
            presented == null -> recorded
            recorded.notAfter >= presented.notAfter -> GrantIssuer.mostGenerous(recorded, presented)
            else -> GrantIssuer.mostGenerous(presented, recorded)
        } ?: return PassCheck.None
        if (grant !== presented) logger.info { "room.pass.recorded peer=${sender.value}: back on the last pass this host signed it" }
        return PassCheck.Good(ReturnPass(grant, presented))
    }

    /**
     * [GrantTrust.verify] by the trust for [grant]'s issuer ([trustFor]), or null when the check could
     * not run on this platform, logged.
     */
    private suspend fun verifyOrNull(sender: PeerId, grant: Grant, presenter: GrantPresenter, now: Long, basis: GrantBasis?): GrantVerdict? =
        try {
            trustFor(grant.issuer)?.verify(grant, presenter, signedRoomId(), now, basis) ?: GrantVerdict.UntrustedIssuer
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.pass.check-failed peer=${sender.value}" }
            null
        }

    /**
     * **Host only.** The pass [presenter] showed in its Proof that lets it back in without vetting
     * (#3222). Good means what [trustFor] says at the moment the Proof is checked: issued by this host
     * as its key, or in its persona's name by a device valid for it now (personas Task 5.5), for the
     * key the Proof just proved or the persona it was proven valid for, for this room, not revoked,
     * not dated ahead, not run out. Of several good ones, the one on the most generous terms
     * ([GrantIssuer.mostGenerous]), since its terms are the ones carried forward.
     *
     * **The cheap fields first.** A pass that does not decode, or whose issuer, subject, scope or end
     * already rules it out, is set aside before any signature is checked. Only what is left costs a
     * signature check, and at most [MAX_PRESENTED_PASSES] are made, since anyone sent a challenge may
     * send a Proof. An honest joiner presents two per subject per signing device, newest first
     * ([passesFrom], [MAX_PRESENTED_PASSES]). A pass signed in this host's persona's name by a device
     * the persona no longer holds valid is set aside with the cheap fields ([mayApply]), so a revoked
     * sibling's newer passes cannot use up the checks before a valid sibling's older one; a Proof
     * crowded with passes for other rooms still has its good pass found.
     *
     * **A check that throws is the host's failure** ([PassCheck.CheckFailed]): the platform's
     * provider could not run, which says nothing of the pass. The caller refuses the joiner with a
     * retryable `HostFailed`, as it does a proof it cannot check, rather than send a device inside its
     * pass to the policy. Every other defect is a verdict, and the pass is ignored.
     */
    private suspend fun presentedPass(sender: PeerId, grants: List<ByteArray>, presenter: GrantPresenter, basis: GrantBasis?): PassCheck {
        if (grants.isEmpty()) return PassCheck.None
        val now = clock().toEpochMilliseconds()
        val roomId = signedRoomId()
        val candidates = grants.mapNotNull(Grant::decode).filter { it.basis == basis && it.mayApply(presenter, roomId, now) }
        if (candidates.size < grants.size) {
            logger.info { "room.pass.set-aside peer=${sender.value} presented=${grants.size} candidates=${candidates.size}" }
        }
        if (candidates.size > MAX_PRESENTED_PASSES) {
            logger.info { "room.pass.too-many peer=${sender.value} candidates=${candidates.size}: checking the first $MAX_PRESENTED_PASSES" }
        }
        var chosen: Grant? = null
        for (grant in candidates.take(MAX_PRESENTED_PASSES)) {
            val verdict = verifyOrNull(sender, grant, presenter, now, basis) ?: return PassCheck.CheckFailed
            if (verdict == GrantVerdict.Valid) {
                chosen = chosen?.let { GrantIssuer.mostGenerous(it, grant) } ?: grant
            } else {
                logger.info { "room.pass.ignored peer=${sender.value} verdict=$verdict" }
            }
        }
        return chosen?.let { PassCheck.Good(ReturnPass(it, presented = it)) } ?: PassCheck.None
    }

    /**
     * Whether this pass could be good here at all, read from its fields alone, with no signature
     * checked: this host issued it, as its key or, hosting as a persona, in that persona's name by a
     * signer the cached persona holds valid now; to [presenter]'s key, or to the persona it presents as; for [roomId] or every room of the
     * issuer's; and it has not run out at [now]. [GrantTrust.verify] checks all of it again; this only
     * spares a signature check on a pass that cannot apply.
     */
    private fun Grant.mayApply(presenter: GrantPresenter, roomId: String, now: Long): Boolean =
        trustFor(issuer) != null &&
            // A sibling the persona no longer holds valid signs nothing good here, and a pile of its
            // newer passes must not use up the checks before a valid sibling's older one: read from
            // the cache, which [cacheOwnPersona] has just brought up to date, at no signature's cost.
            ((issuer as? GrantAuthority.Persona)?.let { hostPersonas().graph(it.persona)?.isValid(it.signer) == true } ?: true) &&
            (subject == GrantSubject.Key(presenter.key) || (presenter is GrantPresenter.PersonaKey && subject == GrantSubject.Persona(presenter.persona))) &&
            coversRoom(roomId) && (notAfter == Grant.NO_EXPIRY || now < notAfter)

    /**
     * **Host only.** The trust that checks a pass issued by [issuer] (personas Task 5.5): [keyTrust]
     * for this host's own key, [personaTrust] for its persona when it hosts as one, by any signer, and
     * `null` for any other issuer, which no trust here honours.
     */
    private fun trustFor(issuer: GrantAuthority): GrantTrust? = when (issuer) {
        GrantAuthority.Key(device.key.id) -> checkNotNull(keyTrust) { "only a host checks a pass" }
        is GrantAuthority.Persona -> personaTrust?.takeIf { issuer.persona == device.passPersona }
        else -> null
    }

    /**
     * **Host only, acting as a stored persona.** Put this host's own persona graph into
     * [HostAdmission.personas] (personas Task 5.5), so [personaTrust] can tell which of the persona's
     * devices speak for it now, merged at [now] on the room's clock, and return that persona. The
     * graph is the one this device's [ActAs.Persona.personas] holds now, merged only when the cache
     * lacks a statement of it, so a revocation this device has heard of reaches the check at once and
     * a check costs no write when nothing is new. It pins nothing: [issueGrant] pins the persona
     * until each pass it signs in the persona's name runs out (#4159), and a check merges it back if
     * the cache evicted it since.
     *
     * A host acting as its device does nothing and returns `null`, and so does one acting as an
     * ephemeral persona: it issues and checks its passes as its one key ([RoomDevice.passPersona]),
     * so nothing reads its graph here, and a pin on a durable cache would outlive the persona.
     *
     * Throws what the cache's write throws.
     */
    private suspend fun cacheOwnPersona(now: Long): PersonaId? {
        if (device.passPersona == null) return null
        val own = device.personaGraph() ?: return null
        val cache = hostPersonas()
        val cached = cache.graph(own.persona)
        val known = cached?.statements.orEmpty().mapTo(HashSet()) { it.hash }
        if (cached == null || own.statements.any { it.hash !in known }) cache.merge(own.persona, own.statements, presenterAdmitted = true, now = now)
        return own.persona
    }

    /** [cacheOwnPersona], false when it threw, logged. */
    private suspend fun ownPersonaCachedOrLogged(sender: PeerId): Boolean = try {
        cacheOwnPersona(clock().toEpochMilliseconds())
        true
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.warn(failure) { "room.persona.own-cache-failed peer=${sender.value}" }
        false
    }

    /** Whether this pass's scope covers [roomId]: a pass for that room, or for every room of its issuer. */
    private fun Grant.coversRoom(roomId: String): Boolean = when (val scope = scope) {
        is GrantScope.Room -> scope.roomId == roomId
        GrantScope.AnyRoomOfIssuer -> true
    }

    /**
     * **Joiner only.** Answer [sender]'s challenge with a proof, if it is one to answer: it echoes this
     * joiner's latest Hello nonce, names this joiner, and is signed by the key it names (#3211).
     *
     * Every challenge is answered on its own, signing [sender] — the fabric sender — as the host's peer
     * id. A failure to sign or check is logged and the challenge goes unanswered; the admit deadline
     * then ends the join, which is the honest outcome for a device that cannot use its own key.
     *
     * **The host is pinned (#4427).** Once a direct `Welcome` from [sender] has been taken, only a
     * challenge naming that exchange's host key and room id is answered, for the life of the room. Any
     * other is one of two things, which look the same on the wire: a forgery (or an exchange relayed
     * from another room of the same host), or the host restarted under its old peer id with a new key
     * or room id. So it is ignored and ends nothing, or one forged frame would end the join. The real
     * host's challenge for the same Hello is still answered. A restarted host sends no such challenge,
     * so every attempt of the reconnect goes unanswered, and its window
     * ([HeartbeatConfig.reconnectWindow]) ends the join with [MembershipEvent.HostLost]. Only a
     * reconnect says Hello again, so that window always runs.
     */
    private suspend fun answerChallenge(sender: PeerId, msg: AdmitMessage.Challenge) {
        val nonce = lock.withLock { latestHelloNonce?.copyOf() }
        val answered = try {
            KeyAdmission.answerChallenge(
                statement = msg.statement,
                latestNonce = nonce,
                // What every Hello this room sends names ([newHello]): the echo a version-2 challenge must carry (F4).
                helloTarget = roomKey,
                selfId = selfId,
                sender = sender,
                scheme = device.scheme,
                joiner = device.key,
                persona = device.persona,
                deviceId = deviceId,
            )
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.challenge.answer-failed from=${sender.value}" }
            return
        }
        val answer = when (answered) {
            is KeyAdmission.ChallengeAnswer.Answer -> answered
            is KeyAdmission.ChallengeAnswer.Ignored -> {
                logger.info { "room.challenge.ignored from=${sender.value}: ${answered.reason}" }
                return
            }
        }
        // Single use belongs to the Hello, not to the record (personas Task 5.3): a challenge for a
        // Hello this sender's Welcome already admitted, the host's own replayed, is not answered again,
        // so it cannot make the exchange new and have the same Welcome taken twice. A late answer to
        // an earlier Hello is dropped too, rather than replace a newer record. Both are read under the
        // lock at the write, since the latest Hello can move while the challenge is verified.
        //
        // The host is pinned here too (#4427), and nowhere else has to check it: what is not recorded is
        // not answered, and a direct `Welcome` is taken only over a recorded challenge.
        val unanswerable = lock.withLock {
            val held = answeredChallenges[sender]
            val pinned = welcomedChallenges[sender]
            when {
                !answersLatestHello(answer.challenge.joinerNonce) -> "it answers an earlier Hello"
                pinned != null && !answer.challenge.signsAsTheSameHost(pinned) ->
                    "it names another host key or room than the host this room was admitted by, so it is a forgery, or that host restarted"
                held != null && held.welcomed && held.challenge.joinerNonce.contentEquals(answer.challenge.joinerNonce) ->
                    "a Welcome from it already admitted that Hello"
                else -> {
                    answeredChallenges[sender] = AnsweredChallenge(answer.challenge)
                    null
                }
            }
        }
        if (unanswerable != null) {
            logger.info { "room.challenge.ignored from=${sender.value}: $unanswerable" }
            return
        }
        val passes = passesFrom(answer.hostKey, answer.challenge.hostPersona, answer.proof.roomId, signer = device.key.id)
        // A proof names a persona only for a joiner admitted as one; a device shows none.
        val statements = if (answer.proof.joinerPersona != null) device.personaStatements() else emptyList()
        val delegation = shownOrNone("delegation") { device.delegationShown() }
        val proof = AdmitMessage.Proof(
            statement = answer.proof.wire,
            grants = passes,
            personaStatements = statements,
            delegation = delegation?.delegation?.wire,
            delegationStatements = delegation?.personStatements.orEmpty().map { it.wire },
            revocations = shownOrNone("revocations") { device.publishedRevocations(roomClock) },
        )
        runCatchingCancellable { seam.sendTo(sender, AdmitMessage.encode(proof)) }
            .onFailure { logger.debug { "room.proof.send-failed to=${sender.value}: $it" } }
    }

    /** What a read [shownOrNone] bounds answered, kept apart from the bound's own `null`. */
    private class Read<T : Any>(val value: T?)

    /**
     * **Joiner only.** [read]'s answer, or `null` when it throws or takes longer than
     * [SHOWN_READ_SHARE_OF_ADMIT] of [admitTimeout], logged: an app's source or a store that fails, or
     * never answers, costs the join what it would have shown, never the join (#4261). Two reads at most
     * are made for one proof, so together they leave half the timeout for the rest of the exchange.
     *
     * The bound's expiry is not a throw, so a `withTimeout` of the source's own that runs out is one of
     * its failures, and this room's cancellation propagates.
     */
    private suspend fun <T : Any> shownOrNone(what: String, read: suspend () -> T?): T? = try {
        val answered = withTimeoutOrNull(admitTimeout / SHOWN_READ_SHARE_OF_ADMIT) { Read(read()) }
        if (answered == null) logger.warn { "room.$what.read-timed-out: the proof goes without" }
        answered?.value
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.warn(failure) { "room.$what.read-failed: the proof goes without" }
        null
    }

    /** This room's [clock], for a store that takes a [Clock]. */
    private val roomClock = object : Clock {
        override fun now(): Instant = clock()
    }

    /**
     * **Joiner only.** The passes this device holds that could let it into [roomId], the room the
     * challenge from [hostKey] named (#3222): what its Proof presents. Only the host's, since a pass is
     * good with no host but the one that issued it (Decided 11): issued as [hostKey] itself, or, when
     * its signed challenge named [hostPersona], in that persona's name by any of its devices (personas
     * Task 5.5). Only those for [roomId] or for every room of the issuer's. The store keeps one per
     * signing device, scope and subject (Decided 21, the ruling of 2026-12-03 on #3949), so that is two
     * per subject for each device that hosted this one, however many rooms it played with them: a
     * revoked or stale sibling's pass is presented beside a good sibling's, never in its place.
     * Newest first, so the host's cap on signature checks ([MAX_PRESENTED_PASSES]) reaches the
     * likeliest good ones. Whether any is good here and now — revoked, run out — is the host's to
     * decide.
     *
     * **Only those naming who this room acts as.** The store holds the device's passes and each of
     * its personas' side by side, and presenting two of them together would tell the host they are
     * one device. So a room presents a pass naming [signer], the key the Proof beside them is signed
     * by, and, when it acts as a persona ([ActAs.Persona]), one naming that persona; never another
     * persona's, nor the device's own in a persona room. A pass naming [signer] alone also keeps a
     * key the store held before out (#3872): one kept across a key replacement, or written by a room
     * still ending after [DeviceKeyStore.forget]. [signer] is this room's [RoomDevice.key], the one key
     * the room ever signs with, so the proof and the passes cannot name two keys.
     *
     * A store that cannot be read presents nothing: the device is then vetted as a newcomer, not left
     * unanswered, and the failure is logged. A room acting as an ephemeral persona ([ActAs.Ephemeral])
     * holds no pass and reads no store ([RoomPasses.None]), so it presents nothing.
     */
    /**
     * Whether this pass was issued by the host [hostKey] proved itself as: as that key, or in the name
     * of [hostPersona], the persona its signed challenge named, by any signer.
     */
    private fun Grant.issuedBy(hostKey: DidKey, hostPersona: PersonaId?): Boolean = when (val issuer = issuer) {
        is GrantAuthority.Key -> issuer.signer == hostKey
        is GrantAuthority.Persona -> hostPersona != null && issuer.persona == hostPersona
    }

    private suspend fun passesFrom(hostKey: DidKey, hostPersona: PersonaId?, roomId: String, signer: DidKey): List<ByteArray> = try {
        val named = setOfNotNull(GrantSubject.Key(signer), device.persona?.let { GrantSubject.Persona(it) })
        device.passes.held()
            .filter { it.issuedBy(hostKey, hostPersona) && it.subject in named && it.coversRoom(roomId) }
            .sortedByDescending { it.issuedAt }
            .map { it.wire }
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.warn(failure) { "room.pass.read-failed" }
        emptyList()
    }

    /**
     * **Joiner only.** A host's `Reject` (#3215). The joiner acts on it only when it names this
     * joiner's latest Hello ([AdmitMessage.Reject.answers]); a refusal of any other exchange — an
     * impostor's, sent to the id it claimed, or a bystander's forgery — is ignored. One that does
     * name it means one of two things:
     * - a reconnect under way → the machine takes it ([JoinerResumeMachine.rejectFlight]): a terminal
     *   code ends the episode, a retryable one schedules another Hello (#1572, #2364);
     * - the first admission → the host refused it; fail loudly (#1178) instead of leaving `join()`'s
     *   consumer hanging.
     *
     * A [RejectCode.Superseded] refusal that names it means neither: another process of this device
     * holds the membership under [AdmitMessage.Reject.supersededBy], and the room ends
     * `Left(self, Superseded(by))` ([claimSuperseded]), on a reconnect and before a first admission
     * alike (Decided 32). It is the one answer a process with no host yet can take as Decided 19's
     * `Farewell`, which only an identified host's is honoured. The ending is claimed in the critical
     * section that read the Hello, so no further Hello goes out after it.
     *
     * One exception, before the first admission only: a [RejectCode.ProtocolMismatch] that names no
     * Hello. A host older than v7 cannot name one, and this is what it says to a v7 Hello; ignoring
     * it would turn its answer into an admit deadline.
     *
     * Whether the `Reject` names the latest Hello, and the flight that Hello's attempt owns, are read
     * in one critical section, so a new Hello cannot be minted between the two.
     */
    private fun handleReject(sender: PeerId, reject: AdmitMessage.Reject) {
        val successor = reject.successor
        val verdict = lock.withLock {
            val answersLatest = answersLatestHello(reject.answers)
            rejectCheckedForTest?.invoke(answersLatest)
            when {
                answersLatest && successor != null -> if (claimSuperseded(successor)) RejectVerdict.Superseded(successor) else RejectVerdict.Ignored
                answersLatest -> if (resumeMachine?.rejectFlight(reject.reason, reject.code) != true) RejectVerdict.FailsAdmission else RejectVerdict.Ignored
                reject.answers == null && reject.code == RejectCode.ProtocolMismatch && !admitted.isCompleted -> RejectVerdict.FailsAdmission
                else -> {
                    logger.info { "room.reject.ignored from=${sender.value} code=${reject.code.id}: it answers no Hello this joiner is waiting on" }
                    RejectVerdict.Ignored
                }
            }
        }
        // Detached, as [failAdmission] is: [leave] cancels the inbound collector this runs on.
        when (verdict) {
            RejectVerdict.FailsAdmission -> scope.launch { failAdmission(AdmissionFailure.Rejected(reject.reason, reject.code), clock()) }
            is RejectVerdict.Superseded -> scope.launch { announceSuperseded(verdict.by) }
            RejectVerdict.Ignored -> Unit
        }
    }

    /** What [handleReject] does with a `Reject`, decided under [lock]. */
    private sealed interface RejectVerdict {
        /** Nothing: it answers no Hello this joiner is waiting on, a reconnect took it, or the room is ending already. */
        data object Ignored : RejectVerdict

        /** The admission fails ([failAdmission]). */
        data object FailsAdmission : RejectVerdict

        /** The room's ending as superseded by [by] was claimed; announce it ([announceSuperseded]). */
        class Superseded(val by: PeerId) : RejectVerdict
    }

    /**
     * **Test-visibility.** Run on the frame thread inside [handleReject]'s critical section, between
     * the check of the Hello a `Reject` names ([answersLatestHello], whose answer it is given) and the
     * flight take: the one point a concurrency test can park to force a caller's attempt to land
     * between the two. Null in production. A test that sets it, sets it before the room handles the
     * `Reject` it means to park, and may clear it once the room handles no more.
     */
    @Volatile
    internal var rejectCheckedForTest: ((answersLatest: Boolean) -> Unit)? = null

    /**
     * **Joiner only.** Whether [welcome] from [sender] may go on to [handleWelcome]: always, except the
     * direct `Welcome` naming this joiner, which must pass [KeyAdmission.checkWelcome] against the
     * challenge from [sender] this joiner answered (personas Task 5.3). That means a signature by the
     * challenge key over the exchange (ProVerif finding F3), checked
     * before any host statement is read, and, from a host acting as a persona, statements that hold
     * that key valid for it now. The persona it proved is kept for the host's roster entry.
     *
     * It fails closed, before anything in the `Welcome` is decoded, unless [sender]'s challenge
     * answered this joiner's **latest** Hello and no direct `Welcome` over it has been taken yet. So a
     * signed `Welcome` from an earlier exchange, replayed under a later Hello's nonce, admits nothing,
     * and once one `Welcome` has admitted a Hello, a copy carrying a heavy statement list cannot hold
     * the incoming collector up decoding it again (#4084).
     *
     * A refused `Welcome` is logged and dropped, never answered, and ends nothing, so a forged one
     * cannot end a join; a check that cannot run here is logged and treated the same way.
     *
     * Runs outside [lock], since the check suspends; the challenge is read, and marked taken, under it.
     */
    private suspend fun checkDirectWelcome(sender: PeerId, welcome: AdmitMessage.Welcome): Boolean {
        if (welcome.assignedPeerId != selfId.value) return true
        val (answered, unusable) = lock.withLock {
            val answered = answeredChallenges[sender]
            answered to when {
                answered == null -> "no challenge from it was answered"
                // Dropped by acceptWelcome anyway; refused here so it neither costs a verify nor takes the exchange.
                !answersLatestHello(welcome.answers) -> "it answers an earlier Hello"
                !answersLatestHello(answered.challenge.joinerNonce) -> "its challenge answered an earlier Hello"
                answered.welcomed -> "a Welcome already admitted that Hello"
                else -> null
            }
        }
        if (answered == null || unusable != null) {
            logger.info { "room.welcome.refused from=${sender.value}: $unusable" }
            return false
        }
        val verdict = try {
            KeyAdmission.checkWelcome(welcome, answered.challenge, device.key.id, device.persona, device.scheme)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.welcome.check-failed from=${sender.value}" }
            return false
        }
        val refuted = mutableListOf<DetachedMember>()
        return when (verdict) {
            is KeyAdmission.WelcomeVerdict.Refused -> {
                logger.info { "room.welcome.refused from=${sender.value}: ${verdict.reason}" }
                false
            }
            is KeyAdmission.WelcomeVerdict.Accepted -> lock.withLock {
                // Taken once: a later copy is refused above, before it is read. Checked again here, at
                // the write, because the lock was let go for the check: a newer challenge can have
                // replaced the record meanwhile.
                if (answered.welcomed || answeredChallenges[sender] !== answered) return@withLock false
                answered.welcomed = true
                welcomedChallenges[sender] = answered.challenge
                refuted += refuteProvisionalEntries(sender, answered.challenge)
                val persona = verdict.hostPersona
                if (persona != null) provenHostPersonas[sender] = persona else provenHostPersonas.remove(sender)
                true
            }.also { refuted.forEach { it.close() } }
        }
    }

    /**
     * **Joiner only; under [lock].** Drop each entry [sender] gave this joiner before its first direct
     * `Welcome` that was checked under another host key or room than [welcomed], the challenge of the
     * exchange that `Welcome` closed (#4123). A forger under the host's peer id can answer the clear
     * nonce of this joiner's first Hello with a challenge of its own and an entry its key signed,
     * ahead of the real host's challenge; this is where that entry goes. An honest host's entries were
     * all checked under its own key and room, so none of them is touched. Returns the inboxes to close
     * outside [lock].
     */
    private fun refuteProvisionalEntries(sender: PeerId, welcomed: Challenge): List<DetachedMember> {
        val entries = provisionalEntries.remove(sender) ?: return emptyList()
        return entries.mapNotNull { (member, checked) ->
            if (checked.signsAsTheSameHost(welcomed)) return@mapNotNull null
            logger.warn { "room.roster.refuted from=${sender.value} names=${member.value}: its entry was signed by a key the host's Welcome did not prove" }
            detachMember(member, LeaveReason.Error(REFUTED_ENTRY))
        }
    }

    /**
     * **Joiner only.** Whether [welcome] from [sender] may go on to [handleWelcome]: always, except a
     * `Welcome` naming another member — a roster copy, or a bootstrap `Welcome` of a burst — which
     * must pass [KeyAdmission.checkRosterEntry] (#4123). That means the host's signature, by the key
     * proved in the exchange whose direct `Welcome` this room last took from [sender]
     * ([welcomedChallenges]) and for the room that exchange named, over every field this room writes
     * into the member's roster entry. So a `Welcome` forged under the host's peer id adds no one under
     * that key, in either shape: the burst's nonce travels in the clear in the joiner's Hello. Nor does
     * an exchange forged whole at a re-Hello move the key or the room the entries are checked against:
     * its challenge is not answered ([answerChallenge], #4427).
     *
     * Until this room has taken a direct `Welcome` from [sender], the challenge it answered from it
     * stands in: a member seated meanwhile is named down this joiner's fan-out lane, which can run
     * ahead of the joiner's own burst, and is taken then, in frame order, so a `Farewell` behind it
     * still finds it. That challenge is anyone's to sign for the nonce the Hello sent in the clear, so
     * each entry taken on it is recorded in [provisionalEntries] and checked again when the `Welcome`
     * comes: one signed under another key or room than the host's exchange named is dropped then
     * ([refuteProvisionalEntries]). It shows on [events] as a `Joined` and then a `Left` with
     * [LeaveReason.Error], before this room is admitted. With no challenge answered, the `Welcome` is
     * dropped. That is no loss: a host sends a member no `Welcome` naming another member until it has
     * seated it, and it seats it only on a proof that answered its challenge.
     *
     * A refused `Welcome` is logged and dropped, never answered, and ends nothing; a check that cannot
     * run here is logged and treated the same way. Runs outside [lock], since the check suspends, and
     * inline on the frame loop, as [checkDirectWelcome] does, so a `Farewell` behind the copy cannot
     * overtake it.
     */
    private suspend fun checkRosterWelcome(sender: PeerId, welcome: AdmitMessage.Welcome): RosterCheck {
        if (welcome.assignedPeerId == selfId.value || welcome.assignedPeerId == sender.value) return RosterCheck.Passed(null)
        val welcomed = lock.withLock { welcomedChallenges[sender] }
        val challenge = welcomed ?: lock.withLock { answeredChallenges[sender]?.challenge }
        if (challenge == null) {
            logger.info { "room.roster.refused from=${sender.value} names=${welcome.assignedPeerId}: no challenge from it was answered" }
            return RosterCheck.Refused
        }
        val verdict = try {
            KeyAdmission.checkRosterEntry(welcome, challenge, device.scheme)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.roster.check-failed from=${sender.value} names=${welcome.assignedPeerId}" }
            return RosterCheck.Refused
        }
        return when (verdict) {
            // Passed on the answered challenge alone, it is checked again once a Welcome proves the key.
            KeyAdmission.RosterVerdict.Accepted -> RosterCheck.Passed(provisionalUnder = challenge.takeIf { welcomed == null })
            is KeyAdmission.RosterVerdict.Refused -> {
                logger.info { "room.roster.refused from=${sender.value} names=${welcome.assignedPeerId}: ${verdict.reason}" }
                RosterCheck.Refused
            }
        }
    }

    /**
     * Joiner-side: handle a [AdmitMessage.Welcome].
     *
     * The host sends Welcome both for the joiner themselves (confirming their own admission)
     * and for each existing member (bootstrapping the joiner's roster view).
     * Either way, add the described peer to our roster if not already there.
     *
     * The **first** Welcome this member accepts identifies its host: every Welcome is minted by
     * the host, so that first sender is the host, and it is recorded for [HostLost] detection
     * (#1994). Only a sender whose challenge this joiner verified can send one it accepts, and the
     * host intro must name the key proved by the exchange whose direct `Welcome` this joiner took
     * from it (#3211, #4429). Waiting for the self-introduction shape instead left the host unidentified across
     * the whole admit burst — see the comment on the assignment below, which also states what
     * that narrowing costs on a flat loom.
     *
     * The self-admission welcome (`assignedPeerId == selfId`) counts only when it names this
     * joiner's latest Hello ([AdmitMessage.Welcome.answers], #3215): then it admits the room, and may
     * close a reconnect ([closeReconnect]). It does not add self to the roster. Whether it closes the
     * reconnect as a restore is read from its membership id, against the one this room already
     * holds ([membership]), never from its `returnKind`.
     */
    private fun handleWelcome(sender: PeerId, welcome: AdmitMessage.Welcome, provisionalUnder: Challenge?) {
        // Members a closing burst dropped (#3615): their inboxes are closed once the lock is released.
        val dropped = mutableListOf<DetachedMember>()
        var pass: IssuedPass? = null
        // One critical section: whether the Welcome answers the latest Hello, and the flight that
        // Hello's attempt owns, are read together, as a Reject's are, so a new Hello cannot be minted
        // between the two (review round 2 on #3614).
        val closed = lock.withLock {
            acceptWelcome(sender, welcome, dropped, provisionalUnder)?.let { restored ->
                // The Welcome answering the latest Hello carries this member's pass (#3221), issued
                // by the key its exchange proved: checkDirectWelcome checked the Welcome against that
                // exchange and recorded it in welcomedChallenges, which is what the pass is checked
                // against, as a renewal is (#4433). It names that Hello, so the pass on it is fresh,
                // never a replay.
                pass = welcome.grant?.let { wire -> welcomedChallenges[sender]?.let { IssuedPass(sender, wire, it.hostKey, it.hostPersona, fresh = true) } }
                closeReconnect(sender, restored)
            }
        }
        dropped.forEach { it.close() }
        // Kept detached, as a Reject's failure is handled: checking and keeping it suspend.
        pass?.let { scope.launch { keepPass(it) } }
        val (flight, verdict) = closed ?: return
        flight?.complete(verdict)
    }

    /**
     * A pass a host sent this joiner: [wire] from [sender], whose proven key is [hostKey] and the
     * persona its signed challenge named, [hostPersona] (`null` for a host acting as its device), both
     * from the exchange whose direct `Welcome` this joiner last took from it ([welcomedChallenges]).
     * [fresh]: it came on the `Welcome` answering this joiner's latest Hello, so it cannot be a replay
     * ([DeviceKeyStore.keepFreshGrant]); a renewal names no Hello and is not.
     */
    private class IssuedPass(val sender: PeerId, val wire: ByteArray, val hostKey: DidKey, val hostPersona: PersonaId?, val fresh: Boolean)

    /**
     * **Joiner only.** A pass renewed by the host while this member is connected (#3221). Taken only
     * from the identified host, as a `Farewell` is, and checked against the key, and the persona,
     * named by the challenge of the exchange whose direct `Welcome` this member last took from it
     * ([welcomedChallenges]). Not the challenge it answered last ([answeredChallenges]), which no
     * `Welcome` has closed yet (#4433).
     */
    private fun handleGrantRenewal(sender: PeerId, renewal: AdmitMessage.GrantRenewal) {
        val pass = lock.withLock {
            welcomedChallenges[sender]?.takeIf { sender == hostPeerId }?.let { IssuedPass(sender, renewal.grant, it.hostKey, it.hostPersona, fresh = false) }
        }
        if (pass == null) {
            logger.info { "room.grant.dropped from=${sender.value}: not this room's host, or no Welcome from it was taken" }
            return
        }
        scope.launch { keepPass(pass) }
    }

    /**
     * **Joiner only.** Keep [pass] in this device's store if it is one: it decodes, names the host that
     * sent it as issuer — its key, or the persona its challenge proved, signed by that same key — and
     * this device as subject — its key, or the persona this room acts as — and carries the issuer's
     * signature, checked in this room's scheme. Anything else is dropped and logged (#3221). The store keeps the newest per
     * issuer and scope ([DeviceKeyStore.keepGrant]), so an older or replayed renewal changes nothing.
     * The pass on the `Welcome` is kept freshly ([DeviceKeyStore.keepFreshGrant]): it also replaces a
     * held pass its host would refuse as dated in the future (Decided 24, Amendment G).
     *
     * A throw from the check or the store is logged here: on Kotlin/Native an escape from this
     * launched coroutine aborts the process.
     *
     * A room acting as a persona ([ActAs.Persona]) keeps the passes naming the persona, or the
     * persona's key, beside the device's own: the store keeps one per signing device, scope and
     * subject, so none displaces another (personas Tasks 3.9 and 5.5), and each room presents only the
     * passes naming who it acts as ([passesFrom]).
     *
     * A room acting as an ephemeral persona ([ActAs.Ephemeral]) checks the pass as any room does, then
     * keeps it nowhere ([RoomPasses.None]): the persona ends with the process, and the device's store
     * is not written.
     */
    private suspend fun keepPass(pass: IssuedPass) {
        val grant = Grant.decode(pass.wire)
        val asHost = setOfNotNull(GrantAuthority.Key(pass.hostKey), pass.hostPersona?.let { GrantAuthority.Persona(it, pass.hostKey) })
        val toMe = setOfNotNull(GrantSubject.Key(device.key.id), device.persona?.let { GrantSubject.Persona(it) })
        val fault = when {
            grant == null -> "it does not decode"
            grant.issuer !in asHost -> "another key issued it"
            grant.subject !in toMe -> "it names another device"
            else -> null
        }
        if (grant == null || fault != null) {
            logger.info { "room.grant.dropped from=${pass.sender.value}: $fault" }
            return
        }
        try {
            if (!grant.isSignedByIssuer(device.scheme)) {
                logger.info { "room.grant.dropped from=${pass.sender.value}: its issuer did not sign it" }
                return
            }
            device.passes.keep(grant, pass.fresh)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "room.grant.keep-failed from=${pass.sender.value}" }
        }
    }

    /**
     * **Joiner only; under [lock].** Whether [answers] names this joiner's latest Hello (#3215): the
     * only answer it acts on. False when there is no latest Hello, so between a reconnect's claim and
     * its first Hello nothing is an answer.
     */
    private fun answersLatestHello(answers: ByteArray?): Boolean {
        val latest = latestHelloNonce
        return answers != null && latest != null && answers.contentEquals(latest)
    }

    /**
     * **Joiner only; under [lock].** [handleWelcome]'s critical section. Returns null unless this is
     * the host's `Welcome` to this member answering its latest Hello — the only one that may close a
     * reconnect — and otherwise whether it restored this room's own membership: `true` when it names
     * the id this room already held, `false` for a fresh admission, whose id this room holds from now
     * on (#3215).
     *
     * Every other `Welcome` it accepts names a member the host vouches for, counted in
     * [namedSinceHello]. The host's own, which closes an admission burst and names the Hello that
     * burst answers, rebuilds the roster when a reconnect closed on the burst answering the latest
     * Hello ([rebuildRoster], #3615); a member it drops goes into [dropped], whose inboxes the caller
     * closes once it has released [lock]. A member it adds on a check made only against an answered
     * challenge, [provisionalUnder] ([RosterCheck.Passed]), is recorded in [provisionalEntries] as it is
     * added.
     */
    private fun acceptWelcome(
        sender: PeerId,
        welcome: AdmitMessage.Welcome,
        dropped: MutableList<DetachedMember>,
        provisionalUnder: Challenge?,
    ): Boolean? {
        run {
            val assignedId = welcome.assigned

            // Joiner-side cross-admit hardening (#1180): once we've identified our host, ignore
            // Welcomes from anyone else — a foreign host on a flat loom must not pollute our roster
            // or hijack hostPeerId. The host sends *every* legitimate Welcome (self-admission,
            // bootstrap, host-intro), so they all share the host's sender; a differing sender is
            // foreign. (Cannot gate on Welcome.roomId — bootstrap/host-intro Welcomes carry null.)
            // Complements the #1172 Change A host-side gate that stops foreign Welcomes at the source.
            val establishedHost = hostPeerId
            if (establishedHost != null && sender != establishedHost) return null

            // Key-proving gate (#3211): every Welcome comes from the host, and a host has signed a
            // challenge before it sends one. So a Welcome from a sender whose challenge this joiner
            // has not verified is dropped, whatever its shape.
            //
            // The host's intro (it names its sender) carries no roster signature, and must carry the
            // key proved by the exchange whose direct Welcome this joiner last took from the sender
            // ([welcomedChallenges]), not merely the challenge it answered last: anyone can sign a
            // challenge for the nonce a Hello sends in the clear, so an intro checked against that
            // one would let a forger plant the host's entry under its own key ahead of the real
            // exchange, and the real intro would then be ignored as already known (#4429). The host
            // sends its intro last in its burst, after the direct Welcome, so an honest intro always
            // finds that Welcome taken; one that arrives before it is dropped.
            if (sender !in answeredChallenges) return null
            if (assignedId == sender && welcome.key != welcomedChallenges[sender]?.hostKey) return null

            // Identify the host from the FIRST Welcome we accept, whatever its shape (#1994).
            //
            // Any Welcome is by definition minted by the host, so the sender of the first one IS
            // the host. Keying on the self-introduction instead (`assignedId == sender`) left
            // `hostPeerId` null across `sendAdmissionBurst`'s whole K+1-send burst — this joiner's
            // own Welcome, one bootstrap Welcome per pre-existing member, and only THEN the host
            // intro — while each bootstrap Welcome had already added its member to this roster.
            // Across that window a joiner holds co-members with no identified host, which is both:
            //   * the capture window for a forged host identity, and
            //   * a transient re-run of #1994 itself: a Quilter collecting `rosterPeers` fires
            //     onPeersChanged -> sendFullStateTo(coJoiner) into PeerNotConnected.
            //
            // This does NOT weaken the #1180 gate above — it strengthens it, by arming it one
            // send earlier. Trade, stated honestly: on a *flat* loom a foreign host whose Welcome
            // arrives first now captures via any Welcome shape rather than only a self-intro. The
            // real host's Welcomes are then rejected by the gate, so that surfaces as a failed
            // join rather than a silent takeover; and on the star fabrics this track targets a
            // joiner has exactly one edge, so it is unreachable there.
            if (establishedHost == null) hostPeerId = sender

            // Learn the room's identity (#1594) from this joiner's own Welcome alone. That one was checked
            // against the exchange it closes, so the id it names is the one the room is pinned to
            // ([welcomedChallenges], #4427). A roster copy names the room too, but one that arrives before
            // that Welcome is checked only against a challenge anyone could have signed, and the id is
            // written once, so a forged copy's would stay. The bootstrap and host-intro Welcomes send null.
            if (assignedId == selfId) adoptRoomIdIfAbsent(welcome.room)

            // Self-admission welcome: it counts only as the answer to this joiner's latest Hello
            // (#3215). An answer to an older one — the Hello before a reconnect, or an attempt this
            // one replaced — admits nothing and closes nothing.
            if (assignedId == selfId) {
                if (!answersLatestHello(welcome.answers)) {
                    logger.debug { "room.welcome.stale from=${sender.value}: it answers no Hello this joiner is waiting on" }
                    return null
                }
                // The host explicitly admitted us — disarm the admit deadline (#1178).
                admitted.complete(Unit)
                val restored = welcome.membership != null && welcome.membership == membership
                welcome.membership?.let { membership = it }
                return restored
            }

            // A burst's member Welcomes and its intro name the Hello the burst answers (#3615). One
            // naming an older Hello comes from an earlier burst, whose view of the roster may be
            // stale by now: a member it names may have left since, so it neither counts nor adds
            // anyone. A roster fan-out copy names no Hello and is taken whenever it gets here, which
            // is only once its signed entry checked ([checkRosterWelcome], #4123).
            if (welcome.answers != null && !answersLatestHello(welcome.answers)) {
                logger.debug { "room.welcome.stale-burst from=${sender.value} names=${assignedId.value}: an earlier burst" }
                return null
            }

            namedSinceHello += assignedId
            // The host's own Welcome is the last of its admission burst (sendAdmissionBurst), and it
            // names the Hello that burst answers. Only the one closing the burst that answered the
            // latest Hello rebuilds: two bursts to this joiner can interleave on the host, and an
            // earlier one's intro landing after the new answer would rebuild on a count that has not
            // yet heard the new burst's members (#3615).
            if (assignedId == sender && rosterRebuildPending && answersLatestHello(welcome.answers)) dropped += rebuildRoster()

            if (admittedById.containsKey(assignedId)) return null // already known
            // Checked only against an answered challenge, and a direct Welcome taken since proved another
            // key. Unreachable while the check runs inline on the frame loop just before this; kept so
            // that an entry is never added on a check its host's Welcome has refuted.
            val welcomed = welcomedChallenges[sender]
            if (provisionalUnder != null && welcomed != null && !provisionalUnder.signsAsTheSameHost(welcomed)) return null
            val identity = MemberIdentity(
                displayName = welcome.displayName,
                sessionId = welcome.sessionId,
                deviceId = welcome.deviceId,
            )
            // The host's assertion, like the key (personas Task 5.2): a malformed id names no persona.
            // The host's own entry carries the persona its signed Welcome proved instead (Task 5.3).
            val persona = if (assignedId == sender) {
                provenHostPersonas[sender]
            } else {
                welcome.persona?.let { named ->
                    PersonaId.parse(named).also { parsed ->
                        if (parsed == null) logger.warn { "room.welcome.persona-malformed peer=${assignedId.value}: the host named a persona id that does not parse; seated as its device" }
                    }
                }
            }
            val member = Member(id = assignedId, identity = identity, key = welcome.key, liveness = Liveness.Connected, persona = persona)
            // The host marks a device let back in on its pass on the roster copy it fans out (#3222);
            // a burst's member Welcomes name members already seated, and carry no mark.
            val returning = if (welcome.returnKind == ReturnKind.Returning && welcome.answers == null) {
                ReturningMark(welcome.previous)
            } else {
                null
            }
            addToRoster(member, returning)
            if (provisionalUnder != null && welcomed == null) {
                provisionalEntries.getOrPut(sender) { mutableMapOf() }[assignedId] = provisionalUnder
            }
        }
        return null
    }

    /**
     * **Joiner only; under [lock].** The admission burst a reconnect closed on has ended with the
     * host's own `Welcome` (#3615): drop every member the host has not named since the Hello it
     * answered ([namedSinceHello]). That burst names every member the host holds, so a member this
     * room still lists and the host did not name left while this room was away, and its `Farewell`
     * went down the link that was down. Without this it stays a ghost until something else notices,
     * and on a star nothing does: this room has no heartbeat edge to it.
     *
     * A dropped member leaves with [LeaveReason.Unobserved]: this room did not see it go and cannot
     * say why. [LeaveReason.Normal] would claim the member chose to leave, and
     * [LeaveReason.PartitionExpired] that its link died. Decided and removed in one section, so no
     * `Welcome` naming it lands in between. The host is never dropped: its own `Welcome`, which calls
     * this, has just been counted as named.
     */
    private fun rebuildRoster(): List<DetachedMember> {
        rosterRebuildPending = false
        val gone = admittedById.keys.filter { it !in namedSinceHello }
        if (gone.isNotEmpty()) logger.info { "room.roster.rebuilt self=${selfId.value} dropped=${gone.map { it.value }}" }
        return gone.mapNotNull { detachMember(it, LeaveReason.Unobserved) }
    }

    /**
     * **Joiner only.** Record the host's [RoomId] from the first direct `Welcome` this joiner takes.
     *
     * Write-once: the id is the room's identity for its whole life, so a later frame must not be able to move it. A host never reaches here at
     * all — the frame dispatch routes `Welcome` to [handleWelcome] only while [role] is
     * [SessionRole.Joiner] — and the `== null` guard would refuse it anyway, since a host's level is
     * non-null from construction.
     *
     * Callers hold [lock]; the write itself is to a [MutableStateFlow] and needs no further guard.
     */
    private fun adoptRoomIdIfAbsent(value: RoomId?) {
        if (value != null && _roomId.value == null) _roomId.value = value
    }

    /**
     * **Joiner only; under [lock].** The host's `Welcome` to this member answered its latest Hello
     * (#3159, Task 1.7): close the reconnect it was sent for, if one is under way, and take the
     * flight. Returns the flight (null between attempts) and the verdict [handleWelcome] completes it
     * with once it releases the lock, or null when there is neither a flight nor an episode to close.
     * Called in the section that found the Welcome names the latest Hello, so no flight installed
     * after that Hello was forgotten can be taken here.
     *
     * [restored]: the Welcome names the membership this room already held (#3215), so the seat came
     * back, and the room emits [MembershipEvent.Resumed] for itself. Any other membership means the
     * seat was gone and this was a fresh admission, which the room keeps (Amendment C): it emits
     * [MembershipEvent.Readmitted] for itself (#3615), never [MembershipEvent.Recovered], whose
     * meaning is a link that healed before its window expired. The flight then settles
     * [ResumeResult.WindowClosed], which is the truth about the seat; the episode is a success all
     * the same ([JoinerResumeMachine.takeFlightForWelcome]).
     *
     * Either way it arms the roster rebuild ([rosterRebuildPending]): the rest of the burst this
     * Welcome heads names every member the host holds, and the host's own Welcome, last in it and
     * naming the same Hello, drops the members this room holds and the host did not name
     * ([rebuildRoster]).
     *
     * **A terminal room closes nothing (#3094).** A reconnect window that expires leaves its flight
     * installed until [leave] takes it. The `Welcome` and the window's verdict are ordered by [lock],
     * and whichever takes it first wins: a `Welcome` handled before the verdict closes the episode,
     * while a verdict that the window was lost marks the room [hostLost] before it releases the
     * lock. A `Welcome` handled after that finds the room terminal, settles the flight as
     * [ResumeResult.WindowClosed], and emits nothing. The take, the check and the closing edge share
     * one critical section, so no `Resumed` can follow `HostLost`.
     *
     * The host is the only sender a joiner takes a `Welcome` from once it has one ([acceptWelcome]),
     * and the joiner's own `Welcome` closes a reconnect only when it names the latest Hello, which
     * went to the host alone, so neither a foreign host nor a late answer to an older Hello closes
     * one.
     *
     * **Only the reconnect loop's own Hello can close an episode early (#3614 round 3, #3215).** An
     * episode's claim forgets the latest Hello ([JoinerResumeMachine.attemptReconnect]), and the next
     * one is minted only by an attempt of that episode, which [JoinerResumeMachine.runReconnect]
     * makes after it has announced the partition. So between the claim and that announcement no
     * `Welcome` names the latest Hello, and none can close the episode before it has opened.
     */
    private fun closeReconnect(
        sender: PeerId,
        restored: Boolean,
    ): Pair<CompletableDeferred<JoinerOutcome>?, JoinerOutcome>? {
        val (flight, closes) = resumeMachine?.takeFlightForWelcome() ?: return null
        if (closes) {
            updateMemberLiveness(sender, Liveness.Connected)
            // The arc the reconnect opened closes on this room's own membership, either way (#3615).
            emitEvent(if (restored) MembershipEvent.Resumed(selfId) else MembershipEvent.Readmitted(selfId))
            // The rest of this Welcome's burst is on its way; the host's own Welcome closes it.
            rosterRebuildPending = true
        }
        return flight to if (closes && restored) ResumeResult.Success else ResumeResult.WindowClosed
    }

    /**
     * Host-side: propagate an authoritative [AdmitMessage.Farewell] for [departed] to every
     * remaining member, so joiners evict the departed peer promptly instead of waiting out
     * their own heartbeat window (#1292).
     *
     * [expired] selects the eviction reason members apply: `false` for a clean
     * [AdmitMessage.Goodbye] ([LeaveReason.Normal] — the #1292 case, which otherwise gets
     * mislabelled as a partition), `true` for a [JoinerReconnectEvent.WindowExpired]
     * ([LeaveReason.PartitionExpired] — the #1557 case, which otherwise never arrives at all
     * on a topology where members have no heartbeat edge to each other).
     *
     * The eviction counterpart of the [AdmitMessage.Welcome] roster-sync broadcast in
     * [admitMember]: the host is the membership authority for joins *and* leaves. Best-effort —
     * a lost Farewell degrades to that member's heartbeat-window eviction *where such a window
     * exists* (a mesh; on a star it does not, which is why the expiry fan-out matters).
     *
     * Goes through [fanOutToOtherMembers] — i.e. each recipient's own [admitLanes] writer — like
     * every other admit fan-out, so at any given member a `Farewell` can never overtake the `Paused`
     * for the same peer (#1781). A FIFO that half the announcements bypass is not a FIFO; this
     * method previously hand-rolled its own copy of the roster-snapshot-then-`scope.launch` shape,
     * which is exactly what created the ordering hole. Roster snapshot still under [lock], sends
     * still outside it.
     */
    private fun propagateFarewell(departed: PeerId, expired: Boolean = false) {
        fanOutToOtherMembers(departed, AdmitMessage.Farewell(departed.value, expired))
    }

    /**
     * Joiner-side: handle an authoritative [AdmitMessage.Farewell] — the host's notification
     * that [farewell]'s peer departed. Stop that peer's liveness detector and remove it from
     * the roster with [LeaveReason.Normal] for a clean leave (#1292), or
     * [LeaveReason.PartitionExpired] when the host is propagating a reconnect-window expiry
     * ([AdmitMessage.Farewell.expired], #1557).
     *
     * **Host-authoritative gate:** only a Farewell from the identified host ([hostPeerId]) is
     * honored. Anything else — a forged Farewell from another joiner, or one arriving before
     * the host is identified — is dropped; the [HeartbeatPartitionDetector] fallback still
     * evicts genuinely-vanished peers. A Farewell naming the host itself is also ignored:
     * host departure is transport-level ([runJoinerTornWatcher] / host-liveness detection),
     * never a roster eviction.
     *
     * A Farewell with [AdmitMessage.Farewell.supersededBy] says the same device took the departed
     * member's seat over under a new id (#3213): the departed member leaves with
     * [LeaveReason.Superseded], and the successor's roster Welcome follows on the same lane. One
     * naming **this** room is the host telling it directly that it was superseded (Decided 19), and
     * ends it ([endSuperseded]).
     */
    private fun handleFarewell(sender: PeerId, farewell: AdmitMessage.Farewell) {
        val departed = farewell.departed
        val successor = farewell.successor
        lock.withLock {
            val host = hostPeerId
            if (host == null || sender != host || departed == host) return
            if (departed != selfId) stopDetector(departed)
        }
        if (departed == selfId) {
            // Detached, as [failAdmission] is: [leave] cancels the inbound collector this runs on.
            if (successor != null) scope.launch { endSuperseded(successor) }
            return
        }
        removeFromRoster(
            departed,
            when {
                successor != null -> LeaveReason.Superseded(by = successor)
                farewell.expired -> LeaveReason.PartitionExpired
                else -> LeaveReason.Normal
            },
        )
    }

    /**
     * **Joiner only.** The host gave this room's seat to [by], the same device under a new peer id,
     * while this room's link to it was down (#3213; Decided 19). Emit `Left(self, Superseded(by))`
     * and end the room, without a `Goodbye` and without ever saying Hello again: another process of
     * this device holds the membership now, and a Hello from here would take it back and start the
     * two of them taking it in turns (the plan's Review Focus 1). Once only; a room that is already
     * ending does neither.
     *
     * **One ending.** A room already host-lost ends as that, so this and [claimHostLost] exclude each
     * other: whichever takes [lock] first ends the room, and the other emits nothing (review round 1
     * on #3614).
     */
    private suspend fun endSuperseded(by: PeerId) {
        if (lock.withLock { claimSuperseded(by) }) {
            endingClaimedForTest?.invoke("superseded")
            announceSuperseded(by)
        }
    }

    /** **Test-visibility.** End this room as superseded by [by]. */
    internal suspend fun endSupersededForTest(by: PeerId) = endSuperseded(by)

    /** **Test-visibility.** Fail this joiner's admission with [reason]. */
    internal suspend fun failAdmissionForTest(reason: AdmissionFailure, at: Instant) = failAdmission(reason, at)

    /**
     * **Test-visibility.** Run once an ending has been claimed under [lock] and before it is announced, given
     * its name: the window in which a second ending must find the first already claimed. Null in production.
     */
    @Volatile
    internal var endingClaimedForTest: (suspend (ending: String) -> Unit)? = null

    /**
     * **Joiner only; under [lock].** Claim this room's ending as superseded by [by]: false when it is
     * ending already. Once claimed the room is terminal ([JoinerResumeMachine] sends no Hello, the
     * admit deadline fails nothing), and the caller owes [announceSuperseded].
     *
     * A failed admission is an ending too: [failAdmission] claims it in one critical section and
     * closes the room in [leave], and a superseded `Reject` checked between the two must not end the
     * room a second time (review of #3697).
     */
    private fun claimSuperseded(by: PeerId): Boolean {
        if (closed || hostLost || admissionFailed || readerFailed || supersededBy != null) return false
        supersededBy = by
        return true
    }

    /**
     * The [SeamReader] stopped on [cause], so no frame reaches this room again (#4340). Ended on a detached
     * coroutine, as [failAdmission] is: [leave] cancels the room's loops, and its caller should not be one.
     */
    private fun readerFailed(cause: Throwable) {
        scope.launch { endBecauseReaderFailed(cause) }
    }

    /**
     * End a room whose reader failed, saying why: `Left(self, Error)`, then [leave] with the same reason, which
     * closes the seam with a [CloseReason.Error] carrying [cause] itself. A room that is ending already for another reason keeps that one.
     */
    private suspend fun endBecauseReaderFailed(cause: Throwable) {
        lock.withLock {
            if (closed || hostLost || admissionFailed || readerFailed || supersededBy != null) return
            readerFailed = true
        }
        endingClaimedForTest?.invoke("reader-failed")
        val reason = LeaveReason.Error("$READER_FAILED: $cause")
        logger.warn { "room.reader-failed self=${selfId.value}: ending the room" }
        emitEvent(MembershipEvent.Left(selfId, reason))
        leave(reason, closeCause = cause)
    }

    /** The second half of [endSuperseded], for a caller whose [claimSuperseded] returned `true`. */
    private suspend fun announceSuperseded(by: PeerId) {
        logger.info { "room.superseded self=${selfId.value} by=${by.value}" }
        emitEvent(MembershipEvent.Left(selfId, LeaveReason.Superseded(by)))
        leave(LeaveReason.Superseded(by))
    }

    // ── Partition detection ───────────────────────────────────────────────────

    /**
     * Watches [Seam.peers] and starts a detector for any admitted member that **gains** a route
     * (#1576).
     *
     * Roster admission and fabric connectivity are independent events: a member can be admitted
     * to the room before the fabric has finished registering it in [Seam.peers] (a late mesh link
     * forming, a re-woven base repopulating). Evaluating the route gate only at admit time would
     * silently forfeit partition detection in those cases, so the gate is re-evaluated on every
     * [Seam.peers] emission. [startDetector] is idempotent, so a member that already has one is
     * untouched.
     *
     * Deliberately start-only. A peer *disappearing* from [Seam.peers] is the definitive
     * transport close that [HeartbeatPartitionDetector] reports as
     * [PartitionEvent.Reason.TransportClosed] — tearing its detector down here would suppress the
     * very eviction the detector exists for.
     *
     * [Seam.peers] is a [StateFlow], so collecting it here does not contend with the
     * single-collection [Seam.incoming] contract (ADR-034) held by [reader].
     */
    private suspend fun runDetectorRouteWatcher() {
        var previous = emptySet<PeerId>()
        seam.peers.collect { emitted ->
            // The emitted list was read before anything here and may already be stale: a sender that
            // left and came back with a fresh Hello since would be "gone" in it. So the list that
            // decides is read again, after marking the challenges: every challenge at or below the
            // mark was opened before that read (#3610).
            val (mark, reachable) = pendingChallenges.markBefore { seam.peers.value }
            lock.withLock {
                // A sender still waiting on its challenge is not a member, so no detector reports it
                // lost. Its leaving the seam is the loss: forget its challenge (#3211). Only a sender
                // that was reachable and no longer is — a Hello may arrive before a fabric lists its
                // sender, and dropping on mere absence would forget that challenge at once. And only a
                // challenge opened before the list was read: the challenges are not under this lock,
                // so a sender back with a fresh Hello while this waits for it opens a newer one, which
                // belongs to its new link (#3610).
                //
                // "Was reachable" counts the emitted list as well as the last read. `collect` decides
                // what to emit next against what it emitted, not against what was read here, so a
                // sender listed in [emitted] and gone by the read would otherwise never be seen leaving
                // (review of #3664).
                for (gone in (previous + emitted) - reachable) pendingChallenges.dropOpenedBy(gone, mark)
                previous = reachable
                if (closed) return@withLock
                for (member in admittedById.values.toList()) {
                    if (member.id in reachable) startDetector(member)
                }
            }
        }
    }

    /**
     * Launches a [HeartbeatPartitionDetector] for [member].
     *
     * The detector is given a [PerPeerSeam] — a thin adapter that filters [rawIncoming]
     * to frames from [member.id] only. This lets the detector subscribe to per-peer
     * ping/pong traffic without competing for the single-consumer [Seam.incoming] channel
     * that [reader] already holds.
     *
     * A separate coroutine collects the detector's events and maps them to [MembershipEvent]s.
     *
     * All of the detector's coroutines — its heartbeat loop, its inbound collector (which
     * subscribes to the never-completing [rawIncoming]), and our event collector — are owned
     * by one child [Job], held with the detector in [detectors]. Cancelling that job via [stopDetector]
     * (or [leave]) tears the whole detector down; without this single owner the heartbeat and
     * inbound coroutines would outlive the evicted member (#1001).
     *
     * ## Route gate (#1576)
     *
     * A detector is started **only for a peer this member can actually reach** — one present in
     * the seam's own [Seam.peers]. That set is exactly the directly-connected peers on every
     * shipped fabric (`docs/fabric-peer-routing.md`); [CompositeSeam] even recomputes it as
     * precisely the reachable set.
     *
     * On a host-relayed **star** (`RoomHubSeam`/`MuxServerLoom`, `MeshSeam` as a hub spoke) a
     * joiner has no route to a co-joiner, so its pings
     * could never be answered — and the detector's *timeout* branch is not gated on the peer
     * being in `link.peers` (only its `TransportClosed` branch is). Silence from an unroutable
     * peer therefore matured into [PartitionEvent.PeerLost] and evicted a healthy member. That
     * peer's presence is instead derived from the host's authoritative fan-out
     * ([AdmitMessage.Paused] / [AdmitMessage.Unpaused] / [AdmitMessage.Farewell], #1557).
     *
     * **#1994's relay does not widen this gate**, and the narrowness is the point: the relay moves
     * *data* between spokes at the room layer ([broadcast] / [sendTo]), while a detector sends
     * through [PerPeerSeam], which delegates straight to [seam]. Data is relayed; liveness is not —
     * see [relayedIncoming] for the inbound half of the same carve-out, and
     * `docs/fabric-peer-routing.md`.
     *
     * The gate is keyed on [Seam.peers] membership rather than on catching
     * [us.tractat.kuilt.core.PeerNotConnected]. The original reason — that `TieredSeam.sendTo`
     * *silently dropped* a peer owned by neither tier — is **no longer true**: #1935 is closed and
     * `TieredSeam` now throws. The gate's design is still right, for a better reason: a membership
     * test is a *positive* statement about reachability, while an exception-keyed check infers it
     * from a failure and so cannot distinguish "no route" from "route, send failed".
     *
     * Kept as a worked example of the stale-citation hazard: a claim tied to an issue number
     * silently inverts when that issue is fixed. Verify before resting an argument on one.
     *
     * Seam membership is dynamic, so [runDetectorRouteWatcher] re-runs this for every admitted
     * member whenever [Seam.peers] grows. A peer *leaving* [Seam.peers] deliberately does **not**
     * stop its detector — that transition is precisely the definitive transport close the
     * detector exists to report.
     *
     * Idempotent: a member that already has a live detector is left alone, so a re-evaluation
     * (or [JoinerResumeHost.restoreHostDetector] racing the watcher) cannot orphan a detector's
     * coroutines.
     *
     * Callers must hold [lock] when invoking this method.
     */
    private fun startDetector(member: Member) {
        if (member.id in detectors) return // steady-state re-evaluation — already monitored, silent
        if (member.id !in seam.peers.value) {
            // #1618 route-gate (#1576) diagnostic: this member is admitted to the roster but the fabric
            // has NOT (yet) reported a route to it in seam.peers, so NO partition detector is started —
            // the member's Wi-Fi drop would then produce no PeerUnresponsive/Partitioned at all. On the
            // NW mesh this is the prime suspect: if this line logs for a peer that is nonetheless in the
            // roster, the break is that NwSeam never surfaced the peer in `peers` (or surfaced then
            // dropped it), not the session heartbeat path. Re-evaluated on every seam.peers emission, so
            // debug-level keeps a persistently-ungated peer from spamming.
            logger.debug {
                "detector.gated peer=${member.id.value} self=${selfId.value} " +
                    "reason=not-in-seam.peers seamPeers=${seam.peers.value.map { it.value }} " +
                    "roster=${admittedById.keys.map { it.value }}"
            }
            return
        }
        val perPeerSeam = PerPeerSeam(seam, member.id, rawIncoming)
        val detector = HeartbeatPartitionDetector(
            link = perPeerSeam,
            peerId = member.id,
            config = heartbeatConfig,
            clock = clock,
        )
        val detectorJob = Job(scope.coroutineContext[Job])
        val detectorScope = CoroutineScope(scope.coroutineContext + detectorJob)
        // Registered BEFORE anything is launched (#3609). [handlePartitionEvent] acts on an event
        // only from the detector registered for its peer, and on an unconfined dispatcher the
        // collector launched below can take an event and reach that check on this thread, under this
        // reentrant lock, before this function returns: registered after, its first event would be
        // dropped as a stale detector's.
        detectors[member.id] = DetectorHandle(detectorJob, detector)
        detector.start(detectorScope)
        detectorScope.launch {
            logger.debug { "detector-collector.start peer=${member.id.value} role=${_role.value}" }
            detector.events.collect { event ->
                if (event is PartitionEvent.PeerLost) {
                    logger.info {
                        "detector-collector.received PeerLost peer=${member.id.value} role=${_role.value} at=${event.at}"
                    }
                }
                handlePartitionEvent(event, detectorJob)
            }
        }
        // #1618 suspect 1: the per-peer detector is now live. If this logs for every admitted mesh peer,
        // detector startup is NOT the break — attention moves to whether healthy pongs keep it alive
        // (suspect 2) and whether the drop fires PeerUnresponsive.
        logger.info {
            "detector.start peer=${member.id.value} self=${selfId.value} " +
                "seamPeers=${seam.peers.value.map { it.value }} roster=${admittedById.keys.map { it.value }} " +
                "config=[interval=${heartbeatConfig.interval} timeout=${heartbeatConfig.timeout} " +
                "window=${heartbeatConfig.reconnectWindow}]"
        }
    }

    /**
     * Cancels the per-peer detector — its heartbeat loop, inbound collector, and event
     * collector — for [peerId]. Callers must hold [lock].
     */
    private fun stopDetector(peerId: PeerId) {
        detectors.remove(peerId)?.job?.cancel()
    }

    /**
     * Test-visibility: is a live per-peer liveness detector currently registered for [peerId]?
     *
     * Exposed for [us.tractat.kuilt.session] tests that assert the host-liveness detector is
     * **silenced for the duration of a reconnect** (so it can't race an in-flight resume) and
     * **restarted on success** ([JoinerResumeMachine], #1037). No production caller reads this.
     */
    internal fun hasDetector(peerId: PeerId): Boolean = lock.withLock { detectors.containsKey(peerId) }

    /**
     * **Test-visibility.** The job of the detector registered for [peerId], or null: the identity
     * [handlePartitionEvent] is given for each event that detector reports (#3609). No production
     * caller reads this.
     */
    internal fun detectorJobForTest(peerId: PeerId): Job? = lock.withLock { detectors[peerId]?.job }

    /**
     * **Test-visibility.** Handle [event] as the collector of the detector whose job is [detector]
     * would. A test passes the job of a detector that has since been replaced to stand in for the one
     * interleaving no single-threaded test can reach (#3609): a collector that took an event off its
     * detector, then lost its thread before its first critical section while the detector was
     * stopped and another started for the same peer. The collector runs nothing that suspends between
     * the two, so a stalled thread is the only way there, and it hands over exactly this pair.
     */
    internal suspend fun handlePartitionEventForTest(event: PartitionEvent, detector: Job) =
        handlePartitionEvent(event, detector)

    /**
     * Test-visibility: is a reconnect attempt currently in flight (its reply slot installed)?
     *
     * Exposed for [us.tractat.kuilt.session] tests that interleave [sayHelloAgain] with the
     * internal auto-reconnect's own attempt (#1280). No production caller reads this.
     */
    internal fun hasPendingResume(): Boolean = resumeMachine?.hasPendingFlight() ?: false

    /**
     * Test-visibility: is a reconnect episode still undecided? Its job is recorded while it runs and
     * cleared in the critical section that decides how the episode ended (#3094).
     */
    internal fun hasReconnectInFlight(): Boolean = resumeMachine?.inFlightReconnectJob() != null

    /**
     * Test-visibility: is a reconnect loop still running? Unlike [hasReconnectInFlight], `false` for an
     * episode whose job [leave] cancelled before it could decide — a superseded room's, say (#3159).
     */
    internal fun isReconnectRunning(): Boolean = resumeMachine?.inFlightReconnectJob()?.isActive == true

    /** Test-visibility: how many resume flights this joiner has started (#3165). */
    internal fun resumeFlightsStarted(): Int = resumeMachine?.flightsStarted() ?: 0

    /**
     * Test-visibility: the current reconnect episode's most recent host `Reject` of a resume, or
     * null when this joiner has not been refused.
     *
     * Exposed for [us.tractat.kuilt.session] tests that assert a refusal *loop* describes itself —
     * the joiner retries every [us.tractat.kuilt.liveness.HeartbeatConfig.interval] for the whole
     * reconnect window, and before #1637's post-mortem that burned its entire budget silently. No
     * production caller reads this; production observes the same record as the `resume.refused`
     * INFO line the machine logs alongside it.
     */
    internal fun lastResumeRefusal(): ResumeRefusal? = resumeMachine?.lastRefusal()

    /**
     * [detector] is the job of the detector that reported [event], and every arm acts only while
     * that detector is still the one registered for the event's peer (#3609). A member's detector is
     * stopped when the member leaves, and a joiner's host detector while a reconnect runs, so an
     * event from one no longer registered is about a membership, or a link, that is over. Cancelling
     * the detector does not stop its collector from handing over an event it has already taken: the
     * collector suspends nowhere between taking an event and the room's lock, so on a multi-threaded
     * dispatcher a thread that stalls there can deliver it after another detector is watching the
     * same peer. Each arm checks in the critical section that acts, as [handlePeerLost] did first.
     */
    private suspend fun handlePartitionEvent(event: PartitionEvent, detector: Job) {
        when (event) {
            is PartitionEvent.PeerUnresponsive -> handleUnresponsive(event, detector)
            is PartitionEvent.PeerRecovered -> markRecovered(event.peerId, event.at, detector)
            is PartitionEvent.PeerLost -> handlePeerLost(event.peerId, event.at, detector)
        }
    }

    /** Whether [detector] is the detector registered for [peerId]. Callers must hold [lock]. */
    private fun isCurrentDetector(peerId: PeerId, detector: Job): Boolean = detectors[peerId]?.job === detector

    /** What [handleUnresponsive] decided under [lock]. */
    private enum class UnresponsiveFork { StaleDetector, Resume, Partition }

    /**
     * Maps a [PartitionEvent.PeerUnresponsive] to a membership event by role + reason.
     *
     * A joiner whose **host** link is lost to a definitive transport close attempts an in-window
     * return via [JoinerResumeMachine.attemptReconnect] (#1037) — re-weaving the base and saying
     * Hello again rather than immediately going terminal. This path races the
     * transport-`Torn` watcher ([runJoinerTornWatcher]); the machine's reconnect guard funnels
     * both into one attempt. Every other case (host watching a joiner; a joiner's non-host peer;
     * a silent [PartitionEvent.Reason.Timeout] partition that may still recover) opens the
     * reconnect window via [markPartitioned].
     *
     * Each fork checks [detector] in the section that acts on it (#3609), and only there. The resume
     * is claimed in the section that checks it: checked in one section and claimed in another, a
     * resume that ended in between, restarting the host detector, would leave this event from the
     * one it replaced to start a second episode on the healed link.
     * [JoinerResumeMachine.attemptReconnect] shares this room's reentrant [lock] and only launches,
     * so nothing suspends under it. A partition is checked by [markPartitioned], in the section that
     * writes the level; a check here as well would be the one that decides on one thread, leaving
     * that one unpinned.
     */
    private suspend fun handleUnresponsive(event: PartitionEvent.PeerUnresponsive, detector: Job) {
        val (fork, isHost) = lock.withLock {
            val isHost = _role.value == SessionRole.Joiner && event.peerId == hostPeerId
            val fork = when {
                !isHost || event.reason != PartitionEvent.Reason.TransportClosed -> UnresponsiveFork.Partition
                !isCurrentDetector(event.peerId, detector) -> UnresponsiveFork.StaleDetector
                else -> {
                    resumeMachine?.attemptReconnect(event.at)
                    UnresponsiveFork.Resume
                }
            }
            fork to isHost
        }
        if (fork == UnresponsiveFork.StaleDetector) {
            logger.debug {
                "membership.unresponsive.stale-detector peer=${event.peerId.value} reason=${event.reason}: " +
                    "a replaced host detector reported it, so it starts no resume"
            }
            return
        }
        val hostTransportClose = fork == UnresponsiveFork.Resume
        logger.info {
            "membership.unresponsive peer=${event.peerId.value} reason=${event.reason} " +
                "isHost=$isHost branch=${if (hostTransportClose) "resume" else "markPartitioned"}"
        }
        // #1618 suspect 2/3: the detector fired PeerUnresponsive — name the peer, the reason
        // (Timeout / TransportClosed / Backpressure), and which fork handles it (host-resume vs
        // markPartitioned). This is the pivot the whole diagnosis turns on: it proving the drop was
        // detected at all is the difference between "the heartbeat path works" and "the peer vanished
        // silently". Its ABSENCE on a Wi-Fi drop (with a detector.start logged earlier) is the signal
        // that pongs never reached the detector.
        logger.info {
            "detector.unresponsive peer=${event.peerId.value} self=${selfId.value} " +
                "reason=${event.reason} fork=${if (hostTransportClose) "host-resume" else "markPartitioned"}"
        }
        // The resume was claimed under the lock above.
        if (!hostTransportClose) markPartitioned(event.peerId, event.at, event.reason.toReconnectReason(), detector)
    }

    /**
     * Apply [Liveness.Partitioned] to [peerId] and announce it, with [reason] saying why the
     * link dropped (#1556).
     *
     * **Idempotent** — a member already partitioned emits no second [MembershipEvent.Partitioned]
     * and re-announces nothing. That matters on a mesh, where a peer both detects the drop locally
     * *and* receives the host's [AdmitMessage.Paused] for it (#1557): whichever arrives first wins,
     * the other is a no-op. The **host** re-arms its reconnect window on re-detection (it owns the
     * window); a non-host preserves the deadline it already holds rather than clobbering an
     * authoritative [AdmitMessage.Paused] with a fresh local estimate.
     *
     * [MembershipEvent.WindowOpened] is the exception to that idempotence: it is emitted on **every**
     * call, from the same `expiresAt` that sets the level. This is the *locally-detected* window's
     * emitter for both roles (#1724, #1618 Drop B) — see the comment at the emission site. A
     * deadline that arrives from whoever actually enforces the hold goes through [refineWindow]
     * instead, which announces too.
     *
     * On the **host** the announcement is also a [AdmitMessage.Paused] fan-out to the remaining
     * members — see [propagatePaused] for why local detection alone is not enough.
     *
     * A no-op unless [detector], the job of the detector that reported the drop, is still the one
     * registered for [peerId], checked in the section that writes the level (#3609). From a detector
     * since replaced, the drop is about a membership or a link that is over: acted on, it would hold
     * a newer, connected seat partitioned and open a window that seat's own detector never closes,
     * since it never saw the peer go quiet.
     */
    private fun markPartitioned(peerId: PeerId, at: Instant, reason: ReconnectReason, detector: Job) {
        // Hoisted above the role gate: previously computed only in the host-only propagatePaused
        // branch, so a joiner had no deadline at all (#1724). The level needs it on both roles.
        // Arithmetic in epoch-millis, converted once — same operands, same order, same truncation
        // as DefaultJoinerReconnectController.openWindow's `at + reconnectWindowMs`, so the
        // deadline on the level *is* the one the controller enforces.
        val localEstimate = Instant.fromEpochMilliseconds(
            at.toEpochMilliseconds() + heartbeatConfig.reconnectWindow.inWholeMilliseconds,
        )
        // Read the role once: the level and the fan-out must agree on which side owns the window.
        val isHost = _role.value == SessionRole.Host
        val (wasPartitioned, level) = lock.withLock {
            if (!isCurrentDetector(peerId, detector)) {
                logger.debug { "membership.partitioned.stale-detector peer=${peerId.value}: a replaced detector reported it" }
                return
            }
            val current = admittedById[peerId] ?: return
            val existing = current.liveness as? Liveness.Partitioned
            // `since` is first-detection, so it agrees with the single MembershipEvent.Partitioned
            // emitted below; an idempotent re-detection must not drift it forward.
            //
            // The host owns the window for its joiners and genuinely re-arms it on re-detection, so
            // it always recomputes. A non-host must PRESERVE a deadline it already holds: that value
            // is either the host's authoritative Paused or its own earlier estimate, and a fresh
            // local estimate is no better than either (F4).
            val level = Liveness.Partitioned(
                since = existing?.since ?: at,
                windowExpiresAt = if (isHost || existing == null) localEstimate else existing.windowExpiresAt,
            )
            // Written under the SAME critical section as the level, and BEFORE the
            // `onPeerUnresponsive` call below hands the same instant to the controller — so no
            // announcement the controller derives from it can be judged against a stale entry.
            //
            // Deliberately NOT `level.since`, even though on a host the two are always equal today
            // (re-detection within one episode is unreachable, so `existing` is null here): `since`
            // is a public contract field defined never to drift on a re-detection, while this line
            // re-arms from the new `at`. Keying the gate on `since` would rest on those two
            // happening to coincide rather than on either one's promise. See [episodeDetectedAtMs].
            episodeDetectedAtMs[peerId] = at.toEpochMilliseconds()
            // Null only for a peer that is not admitted, already excluded above.
            updateMemberLiveness(peerId, level) ?: return
            // Enqueued INSIDE the critical section that decided it (#3625), for the reason at the
            // propagatePaused call below.
            if (existing == null && isHost) {
                propagatePaused(peerId, expiresAtMs = level.windowExpiresAt.toEpochMilliseconds())
            }
            (existing != null) to level
        }
        // localFabric read outside `lock` (which guards admittedById only) and off the zero-lag
        // projection, never a mirrored copy: this runs on the detector's coroutine, so a mirror
        // written by the capability collector could still read Available on a radio death (#1712).
        if (!wasPartitioned) {
            emitEvent(MembershipEvent.Partitioned(peerId, at, reason, localFabric = localFabric.value))
        }
        // WindowOpened is emitted UNCONDITIONALLY — deliberately outside the !wasPartitioned gate,
        // unlike Partitioned. `reconnectController.onPeerUnresponsive` below is also unconditional,
        // and `openWindow` cancels the existing timer and re-arms. Gating this on !wasPartitioned
        // would silently drop every re-announcement, leaving a consumer that missed (or was created
        // after) the first one counting down to a deadline it never learned.
        //
        // The announced deadline is read back off `level`, NOT from `localEstimate`: on a non-host
        // re-detection the level deliberately preserves the host's authoritative deadline, and
        // announcing the fresh local estimate there would tell every consumer the seat expires
        // EARLIER than it actually does.
        //
        // Inline, so no async hop can lose it. Previously the host's window crossed the controller's
        // replay-0 SharedFlow behind a `scope.launch` (discarded when runReconnectEventLoop had not
        // yet subscribed, #1618 Drop B) and the joiner got none at all (reconnectController is null
        // on a joiner, #1724). markPartitioned is role-agnostic, so one emission serves both.
        emitEvent(MembershipEvent.WindowOpened(peerId, level.windowExpiresAt))
        // Same single source of truth for the fan-out. This carries the room's HeartbeatConfig
        // estimate, which is right for the default controller and a placeholder for an injected one —
        // refineWindow re-fans the enforced deadline when the two differ.
        //
        // ORDER is guaranteed; DELIVERY is best-effort. Both fan-outs are enqueued on the SAME
        // recipient's admit lane (#1781/#2048) — they address the same member set, so this estimate
        // cannot arrive after refineWindow's refinement at any recipient and move a remote level
        // backwards. What is still best-effort is whether a given frame arrives at all:
        // a recipient that tears loses it, and `Paused` carries no episode identity,
        // so a LOST refinement leaves that member holding this estimate with no anti-entropy behind it
        // (the drop is logged for exactly that reason).
        //
        // ENQUEUED **BEFORE** `onPeerUnresponsive` BELOW, and that order is the whole guarantee. The
        // queue promises enqueue order == wire order; it cannot promise which of the two is enqueued
        // first. `onPeerUnresponsive` is the head of the refinement's path — the default controller
        // does `scope.launch { openWindow() }`, `openWindow` emits `WindowOpened`, and
        // runReconnectEventLoop collects it on a DIFFERENT coroutine and calls refineWindow ->
        // propagatePaused -> trySend. Called first, that path could win the race and the remote would
        // latch the estimate: exactly the inversion this queue exists to prevent, reintroduced one
        // line above the fix. Nor is the window nanoseconds wide — both paths contend on this same
        // BLOCKING `lock` (refineWindow's, then fanOutToOtherMembers' own), so a collector that
        // reaches it first blocks this coroutine's thread while the refinement encodes and enqueues
        // ahead of it. With the enqueue hoisted, `trySend(estimate)` has returned before the
        // refinement can be *conceived*, so the ordering is structural rather than probable.
        //
        // Nothing below depends on the old order: `propagatePaused` reads only `level` and the
        // roster, `emitEvent` is a non-suspending `tryEmit`, and refineWindow's own gate reads the
        // level this function already wrote.
        //
        // The enqueue sits INSIDE the critical section above, not here (#3625). Here it ran after
        // the lock was released and after the two `emitEvent`s, and anything on that gap could
        // finish a later change to the same member first: a `Goodbye` and a fresh `Hello` put
        // `Farewell` and `Welcome` on each bystander's lane, the late `Paused` followed them, and
        // the bystander held a seated member `Partitioned` with no `Unpaused` to come. A
        // `Resume` in the gap put `Unpaused` ahead of `Paused` the same way (#3026's second
        // concern). With the enqueue there, whatever a LATER section decides about this member is
        // enqueued after this `Paused` on every lane, wherever that section enqueues. An EARLIER
        // section's frame precedes it only if that section also enqueued under its own lock:
        // every `Paused`/`Unpaused` sender now does, and so do an admission's roster `Welcome`
        // ([admitMember], #3630) and the `Goodbye` handler's `Farewell` (#3628).
        // `PausedFanOutOrderConcurrencyTest` parks this thread on the gap.
        // `fanOutToOtherMembers` re-enters the reentrant lock, and its `trySend` into an
        // UNLIMITED lane cannot suspend, so nothing suspend-capable runs under the lock.
        reconnectController?.onPeerUnresponsive(peerId, at.toEpochMilliseconds())
    }

    /**
     * **Either role.** Replace [peerId]'s reconnect deadline with a more authoritative number and
     * announce it — the single authority-hop for *"a better deadline arrived"*, from either source:
     *
     * - on the **host**, from its [JoinerReconnectController]'s [JoinerReconnectEvent.WindowOpened]
     *   — the policy that actually enforces the hold ([runReconnectEventLoop]);
     * - on a **non-host**, from the host's [AdmitMessage.Paused] ([handlePaused]) — the host is the
     *   only holder of the enforced window, so its number supersedes a local estimate.
     *
     * One authority relationship, stated once: whoever enforces the window decides it, and a
     * locally-computed value is a placeholder until they speak. (The role-widening is a
     * documentation fix, not a behaviour change — the body was already role-agnostic; the fan-out
     * line below is the one role-conditional part.)
     *
     * [markPartitioned] computes its deadline from [HeartbeatConfig.reconnectWindow], which is what
     * the default [DefaultJoinerReconnectController] enforces — so for that controller this is a
     * no-op and no duplicate [MembershipEvent.WindowOpened] is announced. But the controller is
     * **injectable** (#1614) precisely so a host can implement a different hold policy — a
     * predicate/unbounded hold that keeps a seat while a durable rejoin record exists. Such a
     * controller is the *owner* of the window and its deadline can be arbitrarily far from
     * `at + reconnectWindow`.
     *
     * **It moves the level *and* announces, always.** Announcing is the load-bearing half: a
     * refinement that silently moved the roster deadline would leave the last
     * [MembershipEvent.WindowOpened] a consumer heard permanently false, counting it down to a
     * deadline the seat is no longer held to — the exact defect #1724 fixes on the other lanes, and
     * it does not become acceptable just because the roster is right. Both surfaces must be true so
     * that a consumer keying on *either* is right; the roster stays authoritative, the event stops
     * lying. The symmetric alternative (never announce a refinement, and document
     * `WindowOpened.expiresAt` as silently supersedable) would additionally cost #1614 its
     * observability — an injected hold policy's deadline would be discoverable only by polling
     * [Room.roster].
     *
     * On the **host** the refined deadline is also fanned out as an authoritative
     * [AdmitMessage.Paused], for the same reason [markPartitioned]'s is: without it a remote
     * member's roster keeps `at + reconnectWindow` forever while the host holds the seat to the
     * injected policy's deadline, so the two rosters disagree with no way to converge.
     *
     * **Order is guaranteed; delivery is not.** This fan-out and [markPartitioned]'s address the same
     * member set, so at each recipient both are enqueued on that recipient's one lane and the
     * estimate can no longer land *after* this refinement and
     * move a remote level backwards — that inversion was real on a multi-threaded dispatcher and is
     * now structurally impossible (#1781). It takes **two** properties, not one: the lane makes
     * enqueue order the wire order, and [markPartitioned] enqueues its estimate *before* it calls
     * `onPeerUnresponsive` — the head of this function's own call path. The queue alone would leave
     * which one is enqueued first a race, because that path runs on a different coroutine; see the
     * comment at that call site. What remains best-effort is whether either frame arrives:
     * a recipient that tears between the roster snapshot and the send loses it, and because `Paused`
     * carries no episode identity there is no anti-entropy to re-assert a *lost* refinement, so the
     * remote keeps the estimate. The drop is logged for that reason.
     * **No fan-out loop is possible:** only a host propagates, and the inbound-`Paused` caller
     * ([handlePaused]) is reached only when `role` is [SessionRole.Joiner] (see the dispatch gate in
     * `handleAdmitFrame`), so a member reacting to a `Paused` can never re-send one.
     *
     * A no-op unless [peerId] is currently [Liveness.Partitioned] — a window announcement arriving
     * after the member recovered or was evicted must not resurrect a stale deadline — a no-op when
     * [episode] names a partition episode that is not the current one, and a no-op when the deadline
     * did not move.
     *
     * **The partition guard alone is narrower than it reads** (#1781). It rejects a deadline for a
     * member that is not partitioned *now*, which covers "recovered, and still recovered" but not
     * "recovered, then partitioned again" — and a controller's
     * [JoinerReconnectEvent.WindowOpened] is emitted from its own `scope.launch`, so an
     * announcement for episode *N* can land after episode *N+1* opened, pass that guard, and move
     * the level **backwards** to *N*'s deadline. The reordering happens *before* this function is
     * reached rather than on the wire after it, so the per-recipient admit lanes cannot see it.
     * Theoretical — the recovery→re-detection gap is at least one [HeartbeatConfig.timeout], orders
     * of magnitude above launch latency, and no failure was ever observed.
     *
     * [episode] closes it by **identity**. A cheap `expiresAt < since` test was considered and
     * rejected as *misleadingly* incomplete: with a window longer than the recovery→re-detection gap
     * — the default controller's 60 s comfortably is — the stale episode's deadline still lands
     * after the new episode's [Liveness.Partitioned.since], so the guard passes and the level still
     * moves backwards, while a future reader believes the case is handled.
     * `WindowEpisodeIdentityTest` is written so that guard leaves it red.
     */
    private fun refineWindow(peerId: PeerId, expiresAt: Instant, episode: WindowEpisode) {
        // The decision is made under the lock and, apart from the fan-out it orders (#3625), ACTED
        // ON outside it, so the one outcome that discards a consumer-supplied value can be logged. Returning straight out of the critical
        // section — as this did — made the gate the only place in this file that drops such a value
        // silently, the absence [fanOutToOtherMembers] and [recordOversizeDrop] already decided has
        // to be diagnosable off-device (#1781).
        val verdict = lock.withLock {
            val current = admittedById[peerId]?.liveness as? Liveness.Partitioned
                ?: return@withLock RefineVerdict.NotPartitioned
            val held = episodeDetectedAtMs[peerId]
            val stale = when (episode) {
                // A null `held` is stale too: an announcement naming an episode this room never
                // recorded a detection for is as unusable as one naming a superseded episode.
                is WindowEpisode.Detected ->
                    if (held == episode.atMs) null else RefineVerdict.StaleEpisode(held, episode.atMs)
                WindowEpisode.Unidentified -> null
            }
            if (stale != null) return@withLock stale
            // The controller now holds this episode's window, whatever its deadline: a refusal it
            // gives from here on is about this partition (see [windowOpenedEpisodeMs]).
            if (episode is WindowEpisode.Detected) windowOpenedEpisodeMs[peerId] = episode.atMs
            if (current.windowExpiresAt == expiresAt) return@withLock RefineVerdict.Unchanged
            updateMemberLiveness(peerId, current.copy(windowExpiresAt = expiresAt))
                ?: return@withLock RefineVerdict.NotPartitioned
            // Enqueued INSIDE the decision's critical section (#3625). Enqueued after the lock was
            // released, a window expiry or a `Goodbye` plus a readmission could put `Farewell` and
            // `Welcome` on a bystander's lane first, and this `Paused` then pinned a seated member
            // `Partitioned` there. See the matching comment in [markPartitioned].
            if (_role.value == SessionRole.Host) {
                propagatePaused(peerId, expiresAtMs = expiresAt.toEpochMilliseconds())
            }
            RefineVerdict.Applied
        }
        when (verdict) {
            RefineVerdict.Applied -> emitEvent(MembershipEvent.WindowOpened(peerId, expiresAt))
            is RefineVerdict.StaleEpisode ->
                // `debug`, not `warn`: a genuine stale race is expected and rare, and the gate
                // dropping it is the fix working. It is logged at all for the OTHER cause — an
                // injected hold policy (#1614) that does not echo the `at` it was handed, whose
                // every refinement is then dropped forever with the deadline stuck at the room's
                // [HeartbeatConfig] estimate. That obligation is stated in
                // [JoinerReconnectController.onPeerUnresponsive]'s KDoc and cannot be
                // compiler-checked, so this line is the only way to see it being broken.
                //
                // IDENTITIES, not a count: `announced` against `held` is what separates "a late
                // announcement for a superseded episode" (held is some other real instant) from
                // "this controller echoes the wrong value" (announced matches no held, ever), and a
                // counter cannot tell those apart.
                logger.debug {
                    "room.window.stale-episode self=${selfId.value} peer=${peerId.value} " +
                        "announced=${verdict.announced} held=${verdict.held} " +
                        "discardedExpiresAt=${expiresAt.toEpochMilliseconds()}"
                }
            // Neither discards a value: NotPartitioned is the documented no-op for a member that
            // recovered or left, and Unchanged means this names the deadline already held.
            RefineVerdict.NotPartitioned, RefineVerdict.Unchanged -> Unit
        }
    }

    /**
     * Restore [Liveness.Connected] for [peerId] and announce it. Idempotent counterpart of
     * [markPartitioned]: a member that was not paused emits nothing and announces nothing.
     *
     * **It also closes the reconnect window it opened** ([JoinerReconnectController.onPeerRecovered],
     * #2556). This is the exact mirror of [markPartitioned]'s `onPeerUnresponsive` call, and its
     * absence was the root of #2556: a blip is restored by the detector alone, so the peer never
     * proves its seat and [JoinerReconnectController.tryResume] — the only other thing that
     * closes a window — is never reached. The window stayed armed behind a member that was already
     * back, and its [JoinerReconnectEvent.WindowExpired] was fanned out as an authoritative
     * `Farewell`, evicting a healthy member from every roster but this one's.
     *
     * Called **outside** the lock, like `onPeerUnresponsive`: an injected hold policy (#1614) is
     * consumer code and must never run under this room's lock.
     *
     * The room does not *rely* on the controller honouring it — [handleWindowExpired] gates every
     * expiry on its own state regardless, which is what makes an injected policy that ignores this
     * merely noisy rather than destructive. Removing the cause and refusing to act on it are
     * separate obligations; this is the first.
     *
     * A no-op unless [detector] is still the one registered for [peerId], for [markPartitioned]'s
     * reason (#3609): a recovery a replaced detector saw would release a seat the current detector
     * holds partitioned, and close its window, while the link it watches is still silent.
     */
    private fun markRecovered(peerId: PeerId, at: Instant, detector: Job) {
        val wasPartitioned = lock.withLock {
            if (!isCurrentDetector(peerId, detector)) {
                logger.debug { "membership.recovered.stale-detector peer=${peerId.value}: a replaced detector reported it" }
                return
            }
            val current = admittedById[peerId] ?: return
            val wasPartitioned = current.liveness is Liveness.Partitioned
            updateMemberLiveness(peerId, Liveness.Connected) ?: return
            // Emitted in the section that healed the seat: a Proof restoring it next decides in a
            // later section and emits its `Resumed` there, so the two are seen in the order they
            // happened. Emitted after the lock, `Recovered` could follow that `Resumed`.
            if (wasPartitioned) emitEvent(MembershipEvent.Recovered(peerId, at))
            // In the deciding critical section, for [markPartitioned]'s reason (#3625): enqueued
            // after it, a re-detection's `Paused` could reach a lane first and this `Unpaused`
            // would then release a member the host holds `Partitioned`.
            if (wasPartitioned && _role.value == SessionRole.Host) propagateUnpaused(peerId)
            wasPartitioned
        }
        if (!wasPartitioned) return
        reconnectController?.onPeerRecovered(peerId, at.toEpochMilliseconds())
    }

    /**
     * Host-side: announce that [peerId]'s seat is held open until [expiresAtMs], by fanning an
     * authoritative [AdmitMessage.Paused] to every *other* member (#1557).
     *
     * Liveness is detected locally, per peer. On a mesh that suffices — every member watches
     * every other. On a star/host-relayed topology a member has no heartbeat edge to another
     * member, so the pause would be invisible to it and [MembershipEvent.Partitioned] would
     * silently mean different things on different topologies. Roster snapshot under [lock]; the send
     * is enqueued on each recipient's own lane, so *delivery* is best-effort (like
     * [propagateFarewell]) but *ordering* against every other announcement **to that recipient** is
     * not — see [admitLanes] (#1781/#2048).
     *
     * Two call sites, both host-side: [markPartitioned] on first detection (the room's
     * [HeartbeatConfig] estimate) and [refineWindow] when the enforcing controller's deadline turns
     * out to differ. A remote member treats a re-sent `Paused` for an already-paused peer as a
     * refinement rather than a no-op (#1724), so the second send lands rather than being dropped —
     * without it, an injected hold policy's deadline would never leave this host.
     */
    private fun propagatePaused(peerId: PeerId, expiresAtMs: Long) {
        fanOutToOtherMembers(peerId, AdmitMessage.Paused(peerId.value, expiresAtMs))
    }

    /**
     * Host-side release counterpart of [propagatePaused] — [peerId] recovered in-window.
     *
     * Shares [propagatePaused]'s queue, which is what makes it safe: [handleUnpaused] no-ops for a
     * member it does not currently hold as [Liveness.Partitioned], so an `Unpaused` that overtook its
     * own `Paused` would be discarded and the late `Paused` would then pin a **recovered** member
     * `Partitioned` in that remote roster forever, with nothing to correct it. Enqueue order is wire
     * order (#1781). The enqueues themselves are ordered by [lock]: [markPartitioned],
     * [refineWindow], [markRecovered] and a Proof's [restoreSeat] each enqueue inside the critical
     * section that decided the transition (#3625), so a restore can no longer land between
     * `markPartitioned`'s state commit and its `Paused` and put `Unpaused` first (#3026's second
     * concern).
     */
    private fun propagateUnpaused(peerId: PeerId) {
        fanOutToOtherMembers(peerId, AdmitMessage.Unpaused(peerId.value))
    }

    // ── Star relay (#1994) ────────────────────────────────────────────────────

    /**
     * What a relayed frame resolves to on this host — **the outcome, carried in the type**.
     *
     * The cases name *what happens*, not just *to whom*, because the host is a **recipient as well
     * as a router** and a resolver that only answers "which peers" cannot say so. [admittedById]
     * never contains [selfId] — `addToRoster` is called only for other peers — so a `Set<PeerId>`
     * resolver silently drops `One(host)` as unresolvable and fans `Everyone` past the host. That
     * would stop a joiner's frames reaching the host at all, and no mesh test could see it.
     *
     * Cardinality stays in the type: [Exactly] *cannot* hold two peers, and removing a branch from
     * the `when` that consumes this *cannot* compile. For per-recipient secrets (`:kuilt-deal`'s
     * card deals) the security property **is** cardinality, so it belongs here.
     */
    private sealed interface Resolved {
        /** Unknown, departed, or self-addressed-by-the-origin destination. Drop it. */
        data object None : Resolved

        /** Addressed to this host alone — deliver locally, forward to nobody. */
        data object SelfOnly : Resolved

        /** Forward to exactly one other member; not for us. */
        data class Exactly(val peer: PeerId) : Resolved

        /** Deliver locally **and** forward to [others] (which may legitimately be empty). */
        data class SelfAndEvery(val others: Set<PeerId>) : Resolved
    }

    /**
     * Whether a relayed payload may be honoured — an **allow-list**, deliberately not a deny-list.
     *
     * Honoured only if it is an explicit channel frame, or claims **no** registered prefix at all
     * (a plain application frame). That excludes admit, lobby, heartbeat and a nested
     * [RelayEnvelope] in one predicate — and excludes a *future* frame family by default rather
     * than requiring someone to remember it.
     *
     * **Why not "re-dispatch with a synthesized sender".** That re-enters [dispatchIncoming], which
     * routes any `0x61` payload to [handleAdmitFrame]. [handleWelcome] is host-authoritative only
     * *after* a host exists, so any admitted joiner could relay a crafted `Welcome` naming itself
     * and capture a co-joiner's `hostPeerId` — then drive every host-authoritative gate on the
     * victim. #1180 hardened that on a flat loom; the four star fabrics were protected by
     * *topology*, and a relay removes that protection on all of them.
     *
     * A relayed admit frame has no legitimate sender: the admit protocol is by construction
     * host↔joiner over the direct edge.
     *
     * **Classified by [RoomFramePrefix.classifies], never by `matches`.** The two planes must agree
     * byte-for-byte: whatever [dispatchIncoming] would deliver as application data on a direct edge
     * must survive the relay, or a frame that works on a mesh vanishes on a star with no error.
     * `matches` is a single-byte test and two of the five families are narrower than their byte —
     * a channel frame needs a 3-byte header, a heartbeat needs the whole `"kuilt.heartbeat.ping"`
     * string — so folding `matches` here silently dropped a spoke's `"keepalive"` broadcast (byte
     * `0x6b`) and every 1–2 byte payload leading with `0x63`, both of which the direct path routes
     * to [routeApplicationFrame]. Delegating to the registry's own classifiers keeps the allow-list
     * shape — a *future* family claims a byte and is excluded by default — without letting the
     * allow-list and the dispatcher drift apart.
     */
    private fun isRelayable(payload: ByteArray): Boolean =
        RoomChannel.isChannelFrame(payload) || RoomFramePrefix.entries.none { it.classifies(payload) }

    /** Host-side: forward and/or deliver one relayed frame, or drop it. */
    private fun handleRelayFrame(sender: PeerId, bytes: ByteArray) {
        if (_role.value != SessionRole.Host) {
            handleRelayedDelivery(sender, bytes)
            return
        }
        // FIRST gate. This arm fires before the `isAdmittedPeer(sender)` arm it precedes, so it
        // inherits none of that arm's gating and must carry its own: every other application-data
        // path in dispatchIncoming is admit-gated, and an ungated relay lets a peer that never
        // completed the handshake drive an N-recipient fan-out per frame.
        if (!isAdmittedPeer(sender)) {
            logger.debug {
                "room.relay.drop self=${selfId.value} from=${sender.value} reason=sender-not-admitted"
            }
            return
        }
        val envelope = RelayEnvelope.decode(bytes) ?: run {
            logger.debug { "room.relay.drop self=${selfId.value} from=${sender.value} reason=malformed" }
            return
        }
        // No trusted relayer tier exists at the room layer, so `trusted` is empty by construction
        // and the rule reduces to `origin == sender`: a spoke may speak only for itself. Shared
        // with :kuilt-cluster, which passes its voter core.
        if (!validFirstHop(sender = sender, origin = envelope.origin, trusted = emptySet())) {
            logger.debug {
                "room.relay.drop self=${selfId.value} from=${sender.value} " +
                    "origin=${envelope.origin.value} reason=origin-spoof"
            }
            return
        }
        if (!isRelayable(envelope.payload)) {
            logger.debug {
                "room.relay.drop self=${selfId.value} origin=${envelope.origin.value} " +
                    "reason=not-relayable"
            }
            return
        }
        // Forwards carry the ORIGINAL bytes unchanged — `dest` is meaningful on this hop only, so
        // there is no per-recipient re-wrapping and `Everyone` stays `Everyone` on the wire.
        when (val resolved = resolveRecipients(envelope)) {
            Resolved.None ->
                logger.debug {
                    "room.relay.drop self=${selfId.value} origin=${envelope.origin.value} " +
                        "dest=${envelope.dest} reason=unresolvable"
                }
            Resolved.SelfOnly -> deliverRelayedPayload(envelope)
            is Resolved.Exactly -> enqueueRelayForward(listOf(resolved.peer), bytes)
            is Resolved.SelfAndEvery -> {
                deliverRelayedPayload(envelope)
                if (resolved.others.isNotEmpty()) enqueueRelayForward(resolved.others.toList(), bytes)
            }
        }
    }

    /**
     * Resolve a relayed frame's destination against the current roster **and this host itself**.
     *
     * A destination the origin addressed to itself, or one naming a peer this room does not hold,
     * resolves to [Resolved.None] and is dropped — never widened into a fan-out, which is how a
     * unicast would leak.
     */
    private fun resolveRecipients(envelope: RelayEnvelope): Resolved = lock.withLock {
        if (closed) return@withLock Resolved.None
        when (val dest = envelope.dest) {
            RelayDest.Everyone ->
                // `others` may legitimately be empty (a 2-peer room): the host is still a
                // recipient, so this is SelfAndEvery(emptySet()), NOT None.
                Resolved.SelfAndEvery(admittedById.keys.filterTo(mutableSetOf()) { it != envelope.origin })

            is RelayDest.One -> when {
                dest.peer == envelope.origin -> Resolved.None
                dest.peer == selfId -> Resolved.SelfOnly
                admittedById.containsKey(dest.peer) -> Resolved.Exactly(dest.peer)
                else -> Resolved.None
            }
        }
    }

    /**
     * Deliver a relayed payload to this member's own consumers, stamped with the **origin**.
     *
     * Shared by the host (which is a recipient of anything addressed to it) and the joiner (after
     * its own gates in [handleRelayedDelivery]). Callers must have already applied [isRelayable].
     *
     * The two surfaces mirror [dispatchIncoming]'s own arms for these payload kinds — channel
     * frames to the channel views, plain application frames to [routeApplicationFrame] — but this
     * is a **narrow, explicit** re-implementation of exactly those two, deliberately *not* a call
     * back into [dispatchIncoming], which would restore the admit-frame path the allow-list exists
     * to remove.
     */
    private fun deliverRelayedPayload(envelope: RelayEnvelope) {
        if (RoomChannel.isChannelFrame(envelope.payload)) {
            val accepted = channelIncoming.tryEmit(Swatch(envelope.payload, sender = envelope.origin))
            if (!accepted) {
                // Relayed delivery is the one place weaker than direct delivery: the direct path
                // uses a suspending `emit` inside the collector, which this cannot. Absence has to
                // be diagnosable off-device (#1781).
                logger.debug {
                    "room.relay.drop self=${selfId.value} origin=${envelope.origin.value} " +
                        "reason=inbound-buffer-full"
                }
            }
        } else {
            routeApplicationFrame(envelope.origin, envelope.payload)
        }
    }

    /**
     * Joiner-side: accept a frame the host relayed on a co-member's behalf.
     *
     * Four gates, each of which must independently hold:
     *
     * 1. **The sender is our identified host.** A relay frame from anyone else is a co-joiner
     *    injecting directly, which on a flat loom is reachable. Depends on `hostPeerId` being set
     *    from the *first* Welcome — see [handleWelcome].
     * 2. **`dest` names us.** The host already resolved this, but the leak boundary is re-checked
     *    at the far end rather than trusting the host's routing — cheap, and it means a misrouting
     *    host cannot silently widen a unicast.
     * 3. **The payload is relayable.** The same allow-list the host applied, applied again: a host
     *    is not trusted to have applied it.
     * 4. **The origin is an admitted member.** Otherwise the frame would be credited to a peer
     *    outside the roster, which the channel views' own `isAdmitted(sender)` filter would drop
     *    anyway — failing here keeps the reason loggable.
     */
    private fun handleRelayedDelivery(sender: PeerId, bytes: ByteArray) {
        val host = lock.withLock { hostPeerId }
        if (host == null || sender != host) {
            logger.debug {
                "room.relay.drop self=${selfId.value} from=${sender.value} " +
                    "host=${host?.value} reason=not-from-host"
            }
            return
        }
        val envelope = RelayEnvelope.decode(bytes) ?: run {
            logger.debug { "room.relay.drop self=${selfId.value} reason=malformed" }
            return
        }
        val addressed = when (val dest = envelope.dest) {
            RelayDest.Everyone -> true
            is RelayDest.One -> dest.peer == selfId
        }
        if (!addressed) {
            logger.debug {
                "room.relay.drop self=${selfId.value} dest=${envelope.dest} reason=not-addressed"
            }
            return
        }
        if (!isRelayable(envelope.payload)) {
            logger.debug {
                "room.relay.drop self=${selfId.value} origin=${envelope.origin.value} " +
                    "reason=not-relayable"
            }
            return
        }
        if (!isAdmittedPeer(envelope.origin)) {
            logger.debug {
                "room.relay.drop self=${selfId.value} origin=${envelope.origin.value} " +
                    "reason=origin-not-admitted"
            }
            return
        }
        deliverRelayedPayload(envelope)
    }

    /**
     * One queued relay forward, for **one** recipient: the original envelope bytes unchanged.
     *
     * [seq] is a gap-detector, not an ordering key — the lane's channel already preserves order. It
     * is assigned at enqueue from the owning [RelayLane]'s own counter, so a hole in the sequence
     * that lane's writer dequeues is *exactly* the set of items [BufferOverflow.DROP_OLDEST]
     * discarded **from that lane**. See [relayForwardsDropped].
     *
     * **Per-lane, not global (#2048).** A single room-wide counter cannot survive per-recipient
     * writers: each writer would dequeue only its own subsequence of it, and every frame stamped for
     * a *different* lane would read as a hole. The old code's counter was correct only because one
     * writer dequeued every item it stamped.
     *
     * [bytes] is shared by reference across the lanes of a multi-recipient forward — the frame is
     * encoded once by the origin and never rewritten (`dest` is meaningful on this hop only), so
     * fanning it out costs one small item per lane rather than a copy.
     */
    private class RelayForward(val bytes: ByteArray, val seq: Long)

    /** Total forwards discarded by relay-lane [BufferOverflow.DROP_OLDEST] overflow, across all lanes. */
    private val relayDropped = atomic(0L)

    /**
     * How many relay forwards this room has silently dropped to overflow.
     *
     * **Why this is counted at all.** [BufferOverflow.DROP_OLDEST] never fails a `trySend`, so the
     * overflow it exists to perform emits *nothing* — the one branch [enqueueRelayForward] can log
     * is a closed channel. A test could therefore "exercise" the bound with a flood and pass
     * identically against a build whose capacity was 4096, and an off-device report of missing
     * frames could not distinguish overflow from any other drop. `deliverRelayedPayload` already
     * argues this case for its own buffer: absence has to be diagnosable off-device (#1781).
     *
     * Exposed `internal` so a test can assert the drop *happened* rather than assuming a flood
     * caused one.
     */
    internal val relayForwardsDropped: Long get() = relayDropped.value

    /** Frames this room refused to put on the wire because their encoded size exceeded the fabric's. */
    private val oversizeDropped = atomic(0L)

    /** One-shot latch so the first oversize drop is a `warn` and the rest are `debug`. */
    private val oversizeWarned = atomic(false)

    /**
     * How many frames this room has dropped for exceeding the fabric's frame ceiling.
     *
     * **Why this is counted, and why the first one is a `warn`.** An oversize drop is *structural,
     * not weather*: the same payload is over the same ceiling every time, so unlike a partition it
     * never heals on its own. A `Quilter` whose anti-entropy frame outgrows the budget as state
     * accretes stops converging **permanently** — roster alive, heartbeats flowing, no data moving
     * — and at `debug` alone there is nothing above the noise floor to say so. This is the same
     * argument [relayForwardsDropped] makes for overflow ("absence has to be diagnosable
     * off-device", #1781), and the one `SeamRaftTransport` makes for logging its own over-budget
     * drop at `warn`: misconfiguration, not weather.
     *
     * Latched rather than repeated so a per-frame drop cannot flood the log; the count carried in
     * every line is what shows the scale.
     *
     * Exposed `internal` so a test can assert the drop *happened* rather than inferring it from
     * absent delivery.
     */
    internal val oversizeFramesDropped: Long get() = oversizeDropped.value

    /**
     * Count an oversize drop and log it — the first at `warn`, subsequent ones at `debug`.
     *
     * [to] is null for a frame this member originated as a broadcast; non-null when this member is
     * the host forwarding somebody else's envelope onward.
     */
    private fun recordOversizeDrop(reason: String, to: PeerId?, sizeBytes: Int, ceilingBytes: Int?) {
        val total = oversizeDropped.incrementAndGet()
        val first = oversizeWarned.compareAndSet(expect = false, update = true)
        val line: () -> String = {
            "room.send.drop self=${selfId.value} " + (to?.let { "to=${it.value} " } ?: "") +
                "reason=$reason size=$sizeBytes ceiling=$ceilingBytes dropped=$total"
        }
        if (first) logger.warn(line) else logger.debug(line)
    }

    /**
     * One recipient's relay lane: the frames waiting for that peer, and the writer draining them.
     *
     * **Separate from [admitLanes], deliberately.** That queue's growth analysis rests on *what
     * enqueues*: membership **transitions**, "on the heartbeat timescale rather than per-frame".
     * Relay traffic is exactly per-frame, so putting it there would invalidate the bound — with
     * [Channel.UNLIMITED] and a `reconnectWindow + timeout` budget, one black-holed spoke would
     * delay every `Paused`/`Unpaused`/`Farewell` *to that same peer* behind it, which is the
     * permanent roster divergence #1781 built that queue to prevent.
     *
     * The policies differ because the contents do. A dropped `Unpaused` pins a recovered member
     * [Liveness.Partitioned] in a remote roster **forever**, so that lane must never drop; a
     * dropped relay frame is loss the [Room] contract already documents (lossy-without-error on a
     * star) and that `Quilter` anti-entropy heals. So this one is **bounded** with
     * [BufferOverflow.DROP_OLDEST] — back-pressure is unavailable here for the same reason it is
     * there (enqueue happens from a non-suspending frame handler), and dropping the *oldest*
     * relayed frame under sustained overload is strictly better than growing without bound.
     *
     * [nextSeq] stamps [RelayForward.seq]; see there for why the counter is per-lane.
     *
     * [finished] is the highest [RelayForward.seq] the writer is done with, and the lane's half of
     * [flush]. A marker in the queue would not work here: [BufferOverflow.DROP_OLDEST] could drop the
     * marker. Comparing stamps is sound where it would not be on an admit lane because this lane has
     * one enqueuer, so a stamp's order is the queue's order, and a forward overflow discards takes
     * its turn from the next stamp up rather than leaving a gap to wait on forever.
     */
    private class RelayLane(
        val queue: Channel<RelayForward>,
        val finished: MutableStateFlow<Long>,
        val writer: Job,
    ) {
        /** Monotonic enqueue counter for **this lane**. First forward on the lane is `1`. */
        val nextSeq = atomic(0L)
    }

    /**
     * Relay lanes, one per recipient (#2048), created on that peer's first forward and torn down
     * when it leaves the roster. Guarded by [lock]; see [relayLaneFor] and [discardLanes].
     *
     * **Why keyed rather than shared.** A single bounded queue drained by a single writer gives a
     * wedged recipient two ways to hurt healthy ones, and the star relay (#1994) made both ordinary
     * rather than exotic. It *delays* them: the writer parks in the wedged `sendTo` for
     * [relaySendBudget], which is [HeartbeatConfig.interval] — 5 s on the shipped defaults — so one
     * black-holed spoke throttled the room's entire relayed data plane to ~0.2 forwards/second. And
     * past that it *evicts* them: [BufferOverflow.DROP_OLDEST] sheds whatever is oldest once the
     * backlog fills, which on a shared buffer includes frames bound for peers that are perfectly
     * healthy. The trigger needs no star topology at all — routing flips to the relay whenever
     * `rosterPeers ⊄ seam.peers`, whose dominant cause on a flat mesh is one member sitting in its
     * reconnect window (#1557/#1614), so a single transiently-partitioned peer could route every
     * other peer's traffic through the host for the whole window. With a lane per recipient, a
     * wedged peer's backlog can only ever cost that peer.
     */
    private val relayLanes = mutableMapOf<PeerId, RelayLane>()

    /**
     * The relay lane for [recipient], created (and its writer launched) on first use — or null when
     * [recipient] is no longer a member, or once the room is terminal.
     *
     * Lazy rather than created at admit time: a peer that is never relayed to costs nothing, and the
     * lane is by construction created before the first frame is enqueued on it, so per-recipient
     * order holds from the first frame without a start-up ordering rule.
     *
     * **The membership re-check is load-bearing, because the relay path takes [lock] TWICE.**
     * [handleRelayFrame] resolves its recipients under one acquisition ([resolveRecipients]), drops
     * the lock, and [enqueueRelayForward] takes it again to get here — so on a multi-threaded scope an
     * eviction can land in the gap, and without this line `getOrPut` would mint a lane, and a writer,
     * for a peer [detachMember] has already reaped. Nothing would ever collect it: the eviction
     * that would have called [discardLanes] has been and gone, and a later duplicate eviction returns
     * early when it removes nothing. That is a leaked writer plus a 64-slot channel per departed peer
     * on a long-lived host, and — worse — a re-admit of the same [PeerId] would be handed the *stale*
     * lane, defeating exactly the fresh-lane property [discardLanes] exists to provide. This is not
     * reachable under a single-threaded test dispatcher (no suspension point separates the two
     * acquisitions), so the guard is not test-pinned and must not be "simplified" away.
     *
     * [admitLaneFor] carries the same check even though its one caller resolves membership and the
     * lane in a *single* critical section and so cannot reach it. The invariant
     * `lanes.keys ⊆ admittedById.keys` is worth having as a local property of the factory rather than
     * an emergent property of one caller's locking shape — which is the same reason this file guards
     * state with explicit primitives instead of relying on where coroutines happen to run.
     *
     * Callers must hold [lock] — the same discipline (and the same "launch a coroutine from inside
     * the critical section" shape) as [startDetector]. The launched body's first act is to receive
     * from an empty channel, so even an eager dispatcher runs it only as far as that suspension.
     */
    private fun relayLaneFor(recipient: PeerId): RelayLane? {
        if (closed || recipient !in admittedById) return null
        return relayLanes.getOrPut(recipient) {
            val queue = Channel<RelayForward>(
                capacity = RELAY_FORWARD_CAPACITY,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            val finished = MutableStateFlow(0L)
            val writer = scope.launch { runRelayForwardWriter(recipient, queue, finished) }
            // However the writer ends, nothing more leaves this lane, so a flush has nothing to wait for.
            // On the job rather than in a `finally`: a writer cancelled before its first dispatch never
            // runs its body. That needs a flush to snapshot the lane between its creation and its discard,
            // with no suspension between those two on a single-threaded dispatcher, so no test pins that
            // half; `RoomFlushTest` pins the started one.
            writer.invokeOnCompletion { finished.value = Long.MAX_VALUE }
            RelayLane(queue, finished, writer)
        }
    }

    /**
     * Per-recipient deadline for one relay forward — [HeartbeatConfig.interval], **not**
     * [admitLanes]'s `reconnectWindow + timeout`.
     *
     * That budget is deliberately loose because an announcement stays meaningful for the whole span
     * of the hold it describes. A relayed data frame does not: it is superseded by the next one,
     * and `Quilter` anti-entropy heals the gap. A budget on the order of one heartbeat interval
     * keeps a wedged spoke from consuming its own lane while staying far above what a healthy link
     * needs.
     *
     * Still load-bearing after per-recipient keying, for a *narrower* reason: it no longer protects
     * other recipients (their lanes are independent), it bounds how long **this** recipient's own
     * next frame waits behind a black hole, and with it the lane's own backlog.
     */
    private val relaySendBudget: Duration get() = heartbeatConfig.interval

    /**
     * Drains one recipient's relay lane. Guard discipline is identical to [runAdmitFanOutWriter] —
     * see its KDoc.
     */
    private suspend fun runRelayForwardWriter(
        recipient: PeerId,
        queue: Channel<RelayForward>,
        finished: MutableStateFlow<Long>,
    ) {
        // Writer-local: this is the only coroutine that ever dequeues this lane, so no atomic is
        // needed. Counting is per-lane; `relayDropped` aggregates across lanes.
        var expectedSeq = 1L
        for (forward in queue) {
            val dropped = forward.seq - expectedSeq
            if (dropped > 0) {
                val total = relayDropped.addAndGet(dropped)
                logger.debug {
                    "room.relay.drop self=${selfId.value} to=${recipient.value} reason=queue-overflow " +
                        "dropped=$dropped total=$total capacity=$RELAY_FORWARD_CAPACITY"
                }
            }
            expectedSeq = forward.seq + 1
            sendRelayForward(recipient, forward)
            finished.value = forward.seq
        }
    }

    /** One forward, best-effort: a failure is this recipient's and is logged. Only our own cancel escapes. */
    private suspend fun sendRelayForward(recipient: PeerId, forward: RelayForward) {
        // The origin checked this frame against ITS ceiling; this hop is a different fabric and
        // may be tighter (a `framed()` link with a smaller `maxFrameSize`, or a composite whose
        // min is set by a narrower ply). Unchecked, the overflow is *destructive* rather than
        // lossy: `MeshSeam.sendTo` swallows the throwable into `removePeer`, so a healthy
        // recipient is evicted as though its link died — and the `catch` below never even sees
        // it. A drop is squarely in contract here (the relay is documented lossy), so check.
        val hopCeiling = seam.maxPayloadBytes
        if (hopCeiling != null && forward.bytes.size > hopCeiling) {
            recordOversizeDrop(
                reason = "forward-over-hop-ceiling",
                to = recipient,
                sizeBytes = forward.bytes.size,
                ceilingBytes = hopCeiling,
            )
            return
        }
        try {
            val accepted = withTimeoutOrNull(relaySendBudget) {
                seam.sendTo(recipient, forward.bytes)
            } != null
            if (!accepted) {
                logger.debug {
                    "room.relay.drop self=${selfId.value} to=${recipient.value} " +
                        "reason=send-budget-exceeded budget=$relaySendBudget"
                }
            }
        } catch (failure: Throwable) {
            // Genuinely OUR cancellation ends the loop; anything else — including a
            // CancellationException a consumer's `sendTo` minted itself — is that
            // recipient's failure and must not kill this recipient's writer.
            currentCoroutineContext().ensureActive()
            logger.debug {
                "room.relay.drop self=${selfId.value} to=${recipient.value} " +
                    "cause=${failure::class.simpleName}: ${failure.message}"
            }
        }
    }

    /**
     * Enqueue a relay forward on each recipient's own lane. Never suspends; drops that lane's oldest
     * frame under sustained overload.
     *
     * The overflow itself is invisible here by construction — `DROP_OLDEST` reports success for the
     * very call that displaces an older item — so it is detected downstream as a gap in
     * [RelayForward.seq].
     *
     * **The stamp is exact because the enqueuer is single-threaded**, not because it is atomic:
     * every call reaches here from [handleRelayFrame] on the room's one [Seam.incoming] collector
     * (the ADR-034 single-collection contract), so `incrementAndGet` and the `trySend` that follows
     * it cannot interleave with another enqueue on the same lane. The counter is nonetheless an
     * atomic so the *value* is safely published to the writer coroutine.
     */
    private fun enqueueRelayForward(recipients: List<PeerId>, bytes: ByteArray) {
        if (recipients.isEmpty()) return
        // Lane resolution under the lock, the trySends after it: nothing suspend-capable sits inside
        // the critical section, matching [fanOutToOtherMembers].
        val lanes = lock.withLock { recipients.mapNotNull { peer -> relayLaneFor(peer)?.let { peer to it } } }
        lanes.forEach { (recipient, lane) ->
            val queued = lane.queue.trySend(RelayForward(bytes, lane.nextSeq.incrementAndGet())).isSuccess
            if (!queued) {
                // DROP_OLDEST never refuses, so the only way `trySend` fails is a closed or
                // cancelled lane: the room went terminal, or this recipient left the roster,
                // between the resolution above and here. Logged for the same reason a dropped
                // fan-out is (#1781).
                logger.debug {
                    "room.relay.drop self=${selfId.value} to=${recipient.value} reason=lane-gone"
                }
            }
        }
    }

    /** What an admit lane queues: a frame to send, or a [flush]'s marker. */
    private sealed interface AdmitLaneItem

    /** An [AdmitFanOut]'s frame once it exists: [Ready] to send, or [Withheld] for [reason]. */
    private sealed interface PendingFrame {
        class Ready(val bytes: ByteArray) : PendingFrame

        class Withheld(val reason: String) : PendingFrame
    }

    /**
     * One queued admit fan-out for one recipient: a frame shared by the whole fan-out. [frame]
     * gives it, suspending until a roster `Welcome` is settled (#4123), and the item holds its place in
     * the lane while it waits. A [PendingFrame.Withheld] one is dropped.
     */
    private class AdmitFanOut(
        val frame: suspend () -> PendingFrame,
        /** [AdmitMessage] subclass name, carried purely so a dropped frame is nameable in the log. */
        val label: String,
    ) : AdmitLaneItem

    /**
     * Marks a place in an admit lane for [flush]. The lane is [Channel.UNLIMITED] and never drops, and it
     * has several enqueuers, so its queue order is the only order there is: stamps like a relay lane's
     * could be taken in one order and enqueued in another.
     */
    private class AdmitBarrier(val passed: CompletableDeferred<Unit>) : AdmitLaneItem

    /** One recipient's admit fan-out lane: the frames waiting for that peer, and its writer. */
    private class AdmitLane(val queue: Channel<AdmitLaneItem>, val writer: Job)

    /**
     * Queued admit fan-outs, **one lane per recipient** (#2048), each drained **in enqueue order**
     * by its own [runAdmitFanOutWriter] coroutine (#1781).
     *
     * Every host-authoritative membership announcement *to bystanders* — [AdmitMessage.Paused],
     * [AdmitMessage.Unpaused], [AdmitMessage.Farewell], and the roster-sync [AdmitMessage.Welcome] —
     * is enqueued here instead of being sent from a fresh `scope.launch` per call or an inline loop,
     * so **enqueue order is wire order**. (Joiner-*directed* frames — the welcome, the roster
     * bootstrap, the host's self-introduction — stay inline: they address the joiner,
     * share no recipient with any fan-out, and so have no order to keep against one.) Two fan-outs
     * raised close together previously had *no ordering relationship at all*: on a multi-threaded
     * dispatcher the second could reach [Seam.sendTo] first, and three of the resulting inversions are
     * silent:
     *
     * - `Paused(estimate)` from [markPartitioned] overtaken by `Paused(refined)` from [refineWindow]
     *   moves a remote member's deadline **backwards**, so it counts an indefinitely-held seat down
     *   to a few seconds and drops it while this host still holds it;
     * - `Unpaused` overtaken by its own `Paused` leaves a **recovered** member pinned
     *   [Liveness.Partitioned] in every remote roster **forever** — [handleUnpaused] no-ops for a
     *   member that is not currently partitioned, and neither frame carries episode identity, so
     *   nothing ever re-asserts the truth. Unbounded, and strictly worse than the wrong deadline.
     * - `Welcome(X)` overtaken by `Farewell(X)` leaves a **departed** member in a bystander's roster
     *   forever: the `Farewell` removes a peer that bystander does not hold yet (a no-op) and the late
     *   `Welcome` then adds it. On a star that bystander has no heartbeat edge to X, so nothing
     *   evicts the ghost. This one is why the welcome fan-out is enqueued here too, and why it is
     *   enqueued in the section that admits rather than after the joiner's own `Welcome` (#3630) —
     *   see [admitMember].
     *
     * This is the dedicated-writer-draining-a-[Channel] pattern (`:kuilt-core`'s
     * `CompositeSeam.capabilityWriter` is the sibling), **not** a `limitedParallelism(1)` confinement
     * crutch: ordering is a property of these queues, not of where coroutines happen to run, so it
     * holds on a genuinely multi-threaded dispatcher. The map itself is guarded by [lock] for the
     * same reason — explicit mutual exclusion, never a single-threaded dispatcher standing in for it.
     *
     * **Keyed by [PeerId], not one global FIFO (#2048).** Every inversion above is a statement about
     * what **one** recipient's roster ends up holding, so per-recipient FIFO is the invariant #1781
     * actually needs and a global FIFO was strictly stronger than required. It was also expensive:
     * one wedged recipient delayed every healthy one by up to [fanOutSendBudget] — `reconnectWindow +
     * timeout`, 75 s on the shipped [HeartbeatConfig] defaults — per item ahead of it. Nothing
     * depends on the order two *different* recipients see frames in: each bystander's roster is
     * derived only from the frames it received, and no announcement asserts anything about another
     * bystander's state. So the guarantee is now, exactly: **whatever a recipient receives, it
     * receives in the order this room raised it.**
     *
     * **[Channel.UNLIMITED] per lane, deliberately.** The alternatives, and why not:
     * - [Channel.CONFLATED] is *wrong*. These are distinct announcements about distinct peers, not a
     *   level where only the latest matters — conflation would drop an `Unpaused` for peer A because
     *   a `Paused` for peer B was enqueued behind it, i.e. manufacture the forever-pinned failure
     *   above on purpose.
     * - A **bounded** buffer must drop (or block) on overflow, and a dropped `Unpaused` *is* that
     *   same forever-pinned failure. Bounding would trade the guarantee this queue exists to provide
     *   for a memory ceiling.
     * - **Backpressure** is not available: [fanOutToOtherMembers] is called from non-suspending
     *   detector callbacks and frame handlers, so a suspending `send` would have to be wrapped in a
     *   launch — reintroducing precisely the unordered hop being removed. Blocking a detector
     *   callback on a slow link would also stall liveness detection itself.
     *
     * Unbounded growth is bounded *in practice* by two things. First, by what enqueues: membership
     * **transitions** (admit / pause / refine / recover / evict), which occur on the heartbeat
     * timescale rather than per-frame, and each item is one shared encoded frame. Second, and
     * load-bearing, by the fact that every send is **budgeted** — see [runAdmitFanOutWriter]. Without
     * that budget a wedged link is not a memory question at all: `Seam.sendTo` can suspend forever
     * (`LinkSeam`'s outbox is bounded and backpressured by design, so a black-holed link parks its
     * caller indefinitely — the #1655 shape), and a parked writer never drains its lane. The budget
     * caps each lane's drain rate at one frame per budget instead, so a lane's backlog is bounded by
     * roster churn over that span — and, since #2048, a wedged peer's backlog is the *only* thing its
     * wedge can grow.
     */
    private val admitLanes = mutableMapOf<PeerId, AdmitLane>()

    /**
     * The admit lane for [recipient], created (and its writer launched) on first use — or null when
     * [recipient] is no longer a member, or once the room is terminal.
     *
     * Lazily, for the same reasons as [relayLaneFor]; see there. Ordering does not depend on when the
     * writer starts: the lane exists before the frame that created it is enqueued, and the channel is
     * unbounded, so anything queued before the writer is first dispatched is drained, not lost.
     *
     * The membership check is **unreachable from the one caller** — [fanOutToOtherMembers] reads
     * `admittedById.keys` and resolves every lane inside a *single* [lock] critical section, so a
     * recipient it names is a member by construction. It is here anyway so
     * `lanes.keys ⊆ admittedById.keys` is a local property of the factory rather than a fact about
     * that caller's shape; see [relayLaneFor], whose path takes the lock twice and where the same
     * line is genuinely load-bearing.
     *
     * Callers must hold [lock].
     */
    private fun admitLaneFor(recipient: PeerId): Channel<AdmitLaneItem>? {
        if (closed || recipient !in admittedById) return null
        return admitLanes.getOrPut(recipient) {
            val queue = Channel<AdmitLaneItem>(Channel.UNLIMITED)
            AdmitLane(queue, scope.launch { runAdmitFanOutWriter(recipient, queue) })
        }.queue
    }

    /**
     * Encode [message] once and **enqueue** it on the lane of every admitted member except [subject].
     * The fan-out is *ordered* here and *sent* by each recipient's [runAdmitFanOutWriter] — see
     * [admitLanes] for why that separation is the fix and not an indirection.
     *
     * The roster snapshot and the lane resolution are taken under [lock] and the enqueues happen
     * after this function's own acquisition is released. A caller already holding [lock] keeps them
     * inside its section — [handleWindowExpired], [releaseHeldSeat], [supersedeSeat] and the
     * `Goodbye` handler (#3628) do, so their `Farewell` is ordered against every later section's
     * enqueues, [admitMember] does for its roster `Welcome` (#3630), and [markPartitioned],
     * [refineWindow], [markRecovered] and [restoreSeat] do for their `Paused`/`Unpaused`
     * (#3625). The
     * lock is reentrant, and a [Channel.trySend] into an unbounded channel cannot suspend, so
     * nothing suspend-capable sits inside a critical section either way.
     *
     * The frame is encoded **once** and the same [ByteArray] is shared by every lane, so keying by
     * recipient costs one small queue item per recipient rather than a copy of the frame. A roster
     * `Welcome` is signed once too ([enqueueFanOut]).
     *
     * A **terminal** room enqueues nothing: [leave] flips `closed` under this same [lock], so a
     * fan-out raised by an in-flight handler after [leave] cannot resurrect a send — matching
     * [broadcast]/[sendTo]'s terminal no-op. [leave] also closes every lane, and `trySend` on a
     * closed channel returns a failed result rather than throwing, so a caller that loses the race
     * with that gate still never sees an exception.
     */
    private fun fanOutToOtherMembers(subject: PeerId, message: AdmitMessage) {
        val ready = PendingFrame.Ready(AdmitMessage.encode(message))
        enqueueFanOut(subject, { ready }, label = message::class.simpleName ?: "AdmitMessage")
    }

    /**
     * [fanOutToOtherMembers] for a [frame] that may not exist yet: a roster `Welcome` waiting on its
     * signature (#4123). Enqueued now, in the caller's section, so its place on every lane is the
     * caller's; [runAdmitFanOutWriter] waits for the frame in that place.
     */
    private fun enqueueFanOut(subject: PeerId, frame: suspend () -> PendingFrame, label: String) {
        val lanes = lock.withLock {
            if (closed) return
            admittedById.keys
                .filter { it != subject }
                .mapNotNull { peer -> admitLaneFor(peer)?.let { peer to it } }
        }
        if (lanes.isEmpty()) return
        lanes.forEach { (recipient, queue) ->
            val queued = queue.trySend(AdmitFanOut(frame = frame, label = label)).isSuccess
            if (!queued) {
                // The lane is UNLIMITED, so the only way `trySend` fails is a closed or cancelled
                // channel: the room went terminal, or this recipient left the roster, between the
                // resolution above and here. Logged for the same reason a dropped send is — absence
                // of an announcement has to be diagnosable off-device (#1781).
                logger.debug {
                    "room.fanout.drop self=${selfId.value} to=${recipient.value} message=$label " +
                        "reason=lane-gone"
                }
            }
        }
    }

    /**
     * One recipient's admit fan-out writer: drains that peer's lane in enqueue order. One coroutine
     * per recipient, so for **that** recipient no later announcement can overtake an earlier one
     * (#1781) — and a peer whose link is wedged holds up nothing but its own lane (#2048).
     *
     * **Survives a throwing recipient — including a cancellation the callee minted itself.**
     * [Seam.sendTo] is the only call in this loop that can throw (a peer may tear between the roster
     * snapshot and the send), and it is guarded *per recipient*. The guard is a `try`/`catch` plus
     * [ensureActive], **not** [runCatchingCancellable]: that helper rethrows *every*
     * `CancellationException`, and a consumer-implemented [Seam] is entitled to hand us one it minted
     * itself. `withTimeout(sendTimeout) { … }` inside a fabric's `sendTo` is the natural way to write
     * one, and it throws `TimeoutCancellationException` — which *is* a `CancellationException` — **to
     * its caller** without cancelling that caller's job. [Loom.weave] documents the obligation not to
     * do that and [Seam.sendTo] now does too, but a contract only some methods carry is exactly what
     * lets this through, so the guard does not rely on it.
     *
     * A rethrow here would be maximally silent: because the throwable *is* a `CancellationException`,
     * the `scope.launch` in [admitLaneFor] is **cancelled rather than failed** — no handler runs,
     * nothing reaches `state`, and there is not even a stack trace. The lane is never closed, so every
     * later `trySend` still reports success while every `Paused`/`Unpaused`/`Farewell` for the room's
     * life is enqueued and never sent: that recipient's roster diverges permanently, with no
     * announcement at all. [ensureActive] is the discriminator (`CompositeSeam.reconcile` in
     * `:kuilt-core` is the sibling): our *own* cancellation still ends the loop, and anything else —
     * cancellation-shaped or not — is that recipient's failure.
     *
     * **Per-[PeerId] lanes shrink this blast radius but do not remove the need for the guard**, and
     * the shrinkage is what makes it easy to under-rate: before #2048 a single mint killed the room's
     * only sender and every remote roster diverged; now it silences exactly one peer, forever, with a
     * queue growing behind it. Forever-silent-and-unbounded for one member is still the #1781 failure,
     * so the guard is load-bearing at the new granularity — see `AdmitFanOutOrderingTest`, which pins
     * it on the recipient that minted the cancellation rather than only on a bystander.
     *
     * **Each send is budgeted.** A wedged recipient must not stall its own later announcements
     * indefinitely. `sendTo` can suspend forever: `LinkSeam`'s outbox is a *bounded*
     * `BufferOverflow.SUSPEND` channel by design, so a black-holed link (one whose `conn.send` never
     * returns and never tears — the #1655 shape) backpressures its caller forever, and a parked writer
     * never drains its lane. [withTimeoutOrNull] bounds it and the frame is dropped and logged like any
     * other undeliverable one. [withTimeoutOrNull] and never bare `withTimeout` — that would hand-mint
     * the very callee-minted cancellation the guard above exists to absorb.
     *
     * The budget is derived, not configured: [HeartbeatConfig.reconnectWindow] plus
     * [HeartbeatConfig.timeout]. Both terms are load-bearing, and the floor is set by what the queue
     * must be able to *carry*, not by what a healthy link needs:
     *
     * - `reconnectWindow`, because an announcement stays meaningful for the whole span of the hold it
     *   describes. A `Paused` may legitimately still be in flight when the `Farewell` that expires the
     *   very same seat is raised — that pair is one of the orderings this queue exists to keep — so a
     *   budget at or below the window would drop the frame it is supposed to be ordering.
     * - plus `timeout`, one detection interval of slack, because the announcement is raised *after*
     *   detection has already elapsed and the window is measured from there.
     *
     * Anything shorter turns the budget into a second, cruder liveness detector that drops frames on a
     * slow-but-alive link the real detector still holds healthy. Anything longer buys nothing: past
     * that point every frame in flight has outlived its own subject. The budget is therefore
     * deliberately **loose** — its job is to make the wedge *finite*, not to be tight.
     *
     * Bounding the send is what makes the growth analysis on [admitLanes] true: a lane drains at no
     * worse than one frame per budget, so a wedged link costs a bounded delay on its own lane rather
     * than an unbounded backlog. Since #2048 that delay is also *all* it costs — a healthy peer's lane
     * is drained by its own writer and never waits on anyone else's.
     *
     * Delivery remains **best-effort** — a torn, wedged, or throwing recipient's frame is dropped and
     * logged, exactly as before. What is guaranteed is *per-recipient order*: whatever a recipient
     * receives, it receives in the order this room raised it.
     */
    private suspend fun runAdmitFanOutWriter(recipient: PeerId, queue: Channel<AdmitLaneItem>) {
        for (item in queue) {
            val fanOut = when (item) {
                is AdmitBarrier -> {
                    item.passed.complete(Unit)
                    continue
                }
                is AdmitFanOut -> item
            }
            try {
                // A roster Welcome's signature is waited for on its own budget (#4123), before the
                // send's starts: the frame's outcome is the one its burst and every other lane share.
                val bytes = when (val frame = fanOut.frame()) {
                    is PendingFrame.Ready -> frame.bytes
                    is PendingFrame.Withheld -> {
                        logger.debug {
                            "room.fanout.drop self=${selfId.value} to=${recipient.value} " +
                                "message=${fanOut.label} reason=${frame.reason}"
                        }
                        continue
                    }
                }
                val accepted = withTimeoutOrNull(fanOutSendBudget) {
                    seam.sendTo(recipient, bytes)
                } != null
                if (!accepted) {
                    logger.debug {
                        "room.fanout.drop self=${selfId.value} to=${recipient.value} " +
                            "message=${fanOut.label} reason=send-budget-exceeded " +
                            "budget=$fanOutSendBudget"
                    }
                }
            } catch (failure: Throwable) {
                // Genuinely OUR cancellation → rethrow and end the loop; anything else (including
                // a CancellationException the consumer's `sendTo` minted itself) is this
                // recipient's failure and must not kill this recipient's writer. See the KDoc.
                currentCoroutineContext().ensureActive()
                logger.debug {
                    "room.fanout.drop self=${selfId.value} to=${recipient.value} " +
                        "message=${fanOut.label} cause=${failure::class.simpleName}: " +
                        "${failure.message}"
                }
            }
        }
    }

    /**
     * Tear down both of [recipient]'s lanes — its queue and its writer — because it has left the
     * roster. Callers must hold [lock]; the sole caller is [detachMember], which is the sole
     * place a peer is removed from [admittedById].
     *
     * **Cancelled, not closed, and that difference is load-bearing.** [leave] closes its lanes so each
     * writer completes on drain rather than dying mid-item; that is right for a room going terminal
     * and wrong here, because a peer that leaves can come back. [addToRoster] supports re-admitting
     * the *same* [PeerId] (its `isReadmit` branch), and a departed peer's stale backlog draining into
     * a re-admitted one is exactly the inversion the lane exists to prevent: a `Paused(Y)` queued
     * before the eviction, delivered after the re-admit, pins a recovered Y [Liveness.Partitioned] in
     * that peer's roster forever. Cancelling the writer additionally aborts a send already parked in a
     * wedged `sendTo`, which closing alone would let complete. A re-admit then mints a fresh lane —
     * new channel, new writer, sequence restarted — with no path back to the old one.
     *
     * The frames discarded here are announcements to a peer that is no longer a member, so discarding
     * them costs nothing: nothing in the roster the departed peer holds matters to this room again.
     */
    private fun discardLanes(recipient: PeerId) {
        admitLanes.remove(recipient)?.let { lane ->
            lane.writer.cancel()
            lane.queue.cancel()
        }
        relayLanes.remove(recipient)?.let { lane ->
            lane.writer.cancel()
            lane.queue.cancel()
        }
    }

    /**
     * Per-recipient deadline for one queued fan-out send — see [runAdmitFanOutWriter] for why the
     * send is bounded at all and why this is [HeartbeatConfig.reconnectWindow] rather than a knob.
     */
    private val fanOutSendBudget: Duration
        get() = heartbeatConfig.reconnectWindow + heartbeatConfig.timeout

    /**
     * Member-side: the host says [paused]'s peer dropped its link and its seat is held open.
     * Apply [Liveness.Partitioned] and emit the same [MembershipEvent.Partitioned] +
     * [MembershipEvent.WindowOpened] pair a locally-detecting peer emits (#1557).
     *
     * **Host-authoritative gate**, identical to [handleFarewell]'s: only a [AdmitMessage.Paused]
     * from the identified host is honored — a forgery from another joiner, or one arriving
     * before the host is identified, is dropped. A Paused naming the host itself is ignored too;
     * host liveness is the [JoinerResumeMachine]'s business, not a roster pause.
     *
     * **Idempotence is split by kind** (#1724): only [MembershipEvent.Partitioned] is idempotent —
     * a mesh peer that already detected the drop locally does not re-announce the partition. The
     * *level* is always refreshed (a local estimate is a guess; the host is authoritative, so
     * returning early would pin the guess for the rest of the window) **and so is
     * [MembershipEvent.WindowOpened]**: the refinement goes through [refineWindow], which moves the
     * level and announces the new deadline together. An earlier revision returned before both
     * emissions, which silently moved the roster deadline while leaving the last `WindowOpened` a
     * consumer heard permanently false — see [refineWindow] for why announcing is the right side of
     * that trade.
     */
    private fun handlePaused(sender: PeerId, paused: AdmitMessage.Paused) {
        val subject = paused.subject
        val hostDeadline = Instant.fromEpochMilliseconds(paused.expiresAt)
        // One clock read for the whole partition, so the level's `since` and the emitted
        // Partitioned's `at` are the same instant. Two reads would describe one partition with two
        // timestamps — invisible under virtual time, real under a wall clock.
        val now = clock()
        // Null ⇒ already partitioned locally, so this Paused is a refinement, not a first
        // detection. The level write for that case belongs to refineWindow, below: doing it here
        // too would either duplicate the write or (worse) tempt a caller to skip the announcement
        // that has to accompany it.
        val firstDetection: Member? = lock.withLock {
            val host = hostPeerId
            if (host == null || sender != host || subject == host || subject == selfId) return
            val current = admittedById[subject] ?: return
            if (current.liveness is Liveness.Partitioned) return@withLock null
            updateMemberLiveness(subject, Liveness.Partitioned(since = now, windowExpiresAt = hostDeadline))
                ?: return
        }
        if (firstDetection == null) {
            // The single authority-hop for "a better deadline arrived": it preserves `since`
            // (first-detection, so it must not drift forward), moves `windowExpiresAt` to the
            // host's number, announces it, and no-ops when the host's number is the one already
            // held. Role-agnostic by construction — its host-only fan-out branch is unreachable
            // from here, since this handler runs only on a joiner.
            refineWindow(subject, hostDeadline, WindowEpisode.Unidentified)
            return
        }
        // The host told us the link dropped; TransportClosed is the honest reason here — we
        // observed no timeout or backpressure ourselves, only the authoritative Paused (#1556).
        // `now` and `hostDeadline` are the single reads hoisted above the lock — not a second
        // `clock()` call and not a re-derivation of `paused.expiresAt`, so one instant and one
        // deadline describe this partition on both the level and the event.
        emitEvent(
            MembershipEvent.Partitioned(
                firstDetection.id,
                now,
                ReconnectReason.TransportClosed,
                localFabric = localFabric.value,
            ),
        )
        emitEvent(MembershipEvent.WindowOpened(firstDetection.id, hostDeadline))
    }

    /**
     * Member-side release counterpart of [handlePaused]: the host says [unpaused]'s peer
     * recovered inside its window. Same host-authoritative gate; idempotent (a no-op when the
     * member is not currently paused).
     */
    private fun handleUnpaused(sender: PeerId, unpaused: AdmitMessage.Unpaused) {
        val subject = unpaused.subject
        val updated = lock.withLock {
            val host = hostPeerId
            if (host == null || sender != host || subject == host || subject == selfId) return
            val current = admittedById[subject] ?: return
            if (current.liveness !is Liveness.Partitioned) return
            updateMemberLiveness(subject, Liveness.Connected) ?: return
        }
        emitEvent(MembershipEvent.Recovered(updated.id, clock()))
    }

    /**
     * [detector], the job of the detector that reported the loss, names the membership the loss is
     * about. A member's detector is stopped when the member is removed ([detachMember]), so a loss
     * from a detector no longer registered for [peerId] is about a membership that is over — and
     * evicting by peer id would remove a newer member admitted under the same id. The check and the
     * eviction share one critical section.
     *
     * The joiner's host arm is checked first, the same way (#3609). Its detector is stopped while a
     * reconnect runs and another started when one succeeds, so a loss from one no longer registered
     * would end a healed room as host-lost, and stop the detector watching it.
     */
    private suspend fun handlePeerLost(peerId: PeerId, at: Instant, detector: Job) {
        logger.info { "handlePeerLost peer=${peerId.value} role=${_role.value} at=$at" }
        val loss = lock.withLock {
            when {
                !isCurrentDetector(peerId, detector) -> PeerLoss.StaleDetector
                _role.value == SessionRole.Joiner && peerId == hostPeerId -> {
                    stopDetector(peerId)
                    PeerLoss.HostLost
                }
                else -> {
                    stopDetector(peerId)
                    PeerLoss.Evicted(detachMember(peerId, LeaveReason.PartitionExpired))
                }
            }
        }
        when (loss) {
            PeerLoss.HostLost -> {
                logger.info { "handlePeerLost.markHostLost peer=${peerId.value}" }
                markHostLost(at, FailureReason.WindowExpired)
            }
            PeerLoss.StaleDetector ->
                logger.debug { "handlePeerLost.stale-detector peer=${peerId.value}: the membership or link it watched has ended" }
            is PeerLoss.Evicted -> {
                logger.info { "handlePeerLost.evict peer=${peerId.value} reason=PartitionExpired" }
                loss.detached?.close()
            }
        }
    }

    /** What [handlePeerLost] decided under [lock]. */
    private sealed interface PeerLoss {
        data object HostLost : PeerLoss

        data object StaleDetector : PeerLoss

        /** [detached] is null when the member was gone already and only its detector was left. */
        class Evicted(val detached: DetachedMember?) : PeerLoss
    }

    /**
     * A reconnect window expired. Decide **once**, under one acquisition of [lock], whether this
     * expiry is one to act on, and in that same section evict (#1618 Track C) and enqueue the
     * authoritative [AdmitMessage.Farewell] (#1557) on every other member's lane.
     *
     * **Why the eviction is not a later step (#3212).** It was: the decision, then the `Farewell`,
     * then [removeFromRoster] by peer id, in sections of their own. A Proof that releases the seat
     * and admits a new member under the same id can land between the decision and the removal — with
     * the default controller it lines up exactly, since the Proof's ask is refused once the window
     * has closed — and the removal then evicted the *new* member, after its Welcome, leaking its
     * detector. Evicted where it was decided, the expiry removes the membership it read, and a Proof
     * landing after finds no seat and admits afresh. Only an eviction fans out, or an absence.
     *
     * **Why the `Farewell` is enqueued in the section too (#3212).** A lane keeps enqueue order, and
     * nothing orders enqueues made from two coroutines after each has released the lock. Enqueued
     * after this section, the `Farewell` could follow the roster `Welcome` a Proof on another thread
     * enqueues for the member it admits next, and a bystander told `Welcome`, then `Farewell`, drops
     * the new member for good (the #2556 split). The same holds for [ExpiryVerdict.AlreadyGone] when
     * this section falls between a Proof's release and its admission. Enqueued here, the `Farewell`
     * precedes every frame a later section enqueues. [fanOutToOtherMembers] takes [lock] again, which
     * is reentrant, and only calls `trySend` on unlimited channels, so nothing suspends under it.
     * `ProvenRestoreConcurrencyTest` pins the order on real threads.
     *
     * **Why one decision and not two (#2556).** These were two statements, and only the second was
     * guarded — on *"is this peer partitioned right now?"*. The fan-out ran first and unguarded, so
     * a window left armed behind a member that had already recovered evicted that member from every
     * *other* roster while this one, correctly, declined: a permanent split, spreading, because
     * [handleFarewell] stops the departed peer's detector and there is no re-admit path behind an
     * admit fan-out. Two guards would have been the same bug one level down — the fan-out reading
     * the level, then the eviction re-reading it, with the recovery free to land between them. The
     * decision has to be atomic with respect to the state it is about, so it is taken here, and
     * everything it drives but the inbox close is done in the same section.
     *
     * **Why liveness alone is not the guard.** [ExpiryVerdict.StaleEpisode] is the other half. The
     * partition guard rejects an expiry for a member that is not partitioned *now*, which covers
     * "recovered, and still recovered" but not "recovered, then partitioned again" — and an expiry
     * naming the *first* episode, arriving while the second is open, would pass it and take a seat
     * whose window has not run out. That is exactly the insufficiency #1781 established for
     * [refineWindow], and it matters more here, not less: moving a deadline is reversible, evicting
     * a seat is not. [JoinerReconnectEvent.WindowExpired.detectedAt] against [episodeDetectedAtMs]
     * is the same identity test [refineWindow] applies, on the same map.
     *
     * **[ExpiryVerdict.AlreadyGone] still fans out, deliberately.** The member being absent from
     * [admittedById] is the *ordinary* path, not an anomaly: the detector's
     * [PartitionEvent.PeerLost] normally fires at the same virtual instant as this event, from the
     * same [heartbeatConfig]-derived window, and which of the two arrives first is scheduling luck.
     * [handlePeerLost] fans nothing out, so gating the `Farewell` on membership would make #1557's
     * whole guarantee a race — a star topology's bystander would evict, or not, depending on
     * coroutine order. There is nothing left to evict, so only the fan-out runs.
     *
     * Idempotent throughout: [detachMember] guards a duplicate [MembershipEvent.Left], so a late
     * `PeerLost` after this arm emits nothing. Host-only, since [reconnectController] is null
     * on a joiner — it never pre-empts a joiner's terminal `HostLost` path.
     */
    private fun handleWindowExpired(event: JoinerReconnectEvent.WindowExpired) {
        val peerId = event.peerId
        val verdict = lock.withLock {
            val current = admittedById[peerId]
            if (current == null) {
                // In this section, like the eviction's: see the KDoc.
                propagateFarewell(peerId, expired = true)
                return@withLock ExpiryVerdict.AlreadyGone
            }
            if (current.liveness !is Liveness.Partitioned) {
                // Absent from [episodeDetectedAtMs]: [detachMember] reaped this id's entry, so the
                // member here is a newer admission, connected since it was seated.
                return@withLock ExpiryVerdict.Recovered(readmitted = peerId !in episodeDetectedAtMs)
            }
            val held = episodeDetectedAtMs[peerId]
            // A null `held` is stale too, for [refineWindow]'s reason: an expiry naming an episode
            // this room recorded no detection for is as unusable as one naming a superseded
            // episode. Unreachable on a host today — `markPartitioned` is the only writer of
            // `Liveness.Partitioned` here and it writes the map in the same critical section, and
            // `detachMember` reaps the two together — so the log line below is how a reader
            // would find out that stopped being true.
            if (held != event.detectedAt) return@withLock ExpiryVerdict.StaleEpisode(held, event.detectedAt)
            // Evicted in the section that decided to, so the eviction is of the membership just read.
            // Acted on in a later section, a Proof could release that seat and admit a new member
            // under the same id in between, and this would then evict the new one.
            val evicted = checkNotNull(detachMember(peerId, LeaveReason.PartitionExpired)) { "the seat was read under this lock" }
            propagateFarewell(peerId, expired = true)
            ExpiryVerdict.Expired(evicted)
        }
        when (verdict) {
            is ExpiryVerdict.Expired -> {
                logger.info {
                    "windowExpired.evict peer=${peerId.value} reason=PartitionExpired episode=${event.detectedAt}"
                }
                verdict.evicted.close()
            }
            ExpiryVerdict.AlreadyGone ->
                logger.info { "windowExpired.farewellOnly peer=${peerId.value} episode=${event.detectedAt}" }
            is ExpiryVerdict.Recovered ->
                if (verdict.readmitted) {
                    // `debug`: the expected end of a race the default controller runs. A Proof whose
                    // ask was refused because this window had just closed released the seat and
                    // admitted its joiner afresh before this expiry was handled, so the expiry is
                    // about a membership that is over.
                    logger.debug {
                        "windowExpired.suppressed peer=${peerId.value} reason=readmitted " +
                            "episode=${event.detectedAt} at=${event.at}"
                    }
                } else {
                    // This suppressed an **irreversible** action against a healthy member whose
                    // membership is the one the window was opened for. `debug`, because the shipped
                    // [DefaultJoinerReconnectController] reaches it on purpose, ordering its calls by
                    // their instant (#3673), in two ways: a stale open that lands on a finished newer
                    // window opens a window of its own, and a recovery that is not strictly later than
                    // the window (a clock that stepped back or did not move) is ignored, leaving the
                    // window armed. The third cause is a hold policy (#1614) that does not honour
                    // [JoinerReconnectController.onPeerRecovered], a contract breach nothing can check
                    // at compile time.
                    logger.debug {
                        "windowExpired.suppressed peer=${peerId.value} reason=recovered " +
                            "episode=${event.detectedAt} at=${event.at}"
                    }
                }
            is ExpiryVerdict.StaleEpisode ->
                // `debug`, matching `room.window.stale-episode`: a genuine late expiry racing a
                // re-detection is expected and rare, and dropping it is the gate working.
                // IDENTITIES, not a count — `announced` against `held` separates "a late expiry for
                // a superseded episode" (held is some other real instant) from "this controller
                // echoes the wrong value" (announced matches no held, ever).
                logger.debug {
                    "windowExpired.stale-episode self=${selfId.value} peer=${peerId.value} " +
                        "announced=${verdict.announced} held=${verdict.held} at=${event.at}"
                }
        }
    }

    private suspend fun markHostLost(at: Instant, reason: FailureReason) {
        if (claimHostLost()) {
            endingClaimedForTest?.invoke("host-lost")
            announceHostLost(at, reason)
        }
    }

    /** **Test-visibility.** End this room as host-lost, as every path that finds the host gone does. */
    internal suspend fun markHostLostForTest(at: Instant, reason: FailureReason) = markHostLost(at, reason)

    /**
     * Sets [hostLost] and returns whether this call set it: the one place the flag is raised. A
     * superseded room is never host-lost: it was told why it ended, and its own `leave()` follows.
     */
    private fun claimHostLost(): Boolean = lock.withLock {
        if (supersededBy != null || readerFailed) return false
        val was = hostLost
        hostLost = true
        !was
    }

    /** The second half of [markHostLost], for a caller whose [claimHostLost] returned `true`. */
    private suspend fun announceHostLost(at: Instant, reason: FailureReason) {
        emitEvent(MembershipEvent.HostLost(at, reason, localFabric = localFabric.value))
        leave(LeaveReason.Error("host lost"))
    }

    /**
     * Updates the in-memory [Member] for [peerId] to reflect [liveness].
     *
     * Returns the updated [Member], or null if [peerId] is not an admitted member.
     * Callers must hold [lock] when invoking this method.
     */
    private fun updateMemberLiveness(peerId: PeerId, liveness: Liveness): Member? {
        val current = admittedById[peerId] ?: return null
        val updated = current.copy(liveness = liveness)
        admittedById[peerId] = updated
        _roster.update { current -> current.map { if (it.id == peerId) updated else it }.toSet() }
        return updated
    }

    // ── Roster management ────────────────────────────────────────────────────

    /**
     * Adds (or refreshes) [member] in [admittedById], [_roster], and [_rosterPeers].
     * Callers must hold [lock].
     *
     * Idempotent re-admit: when [member]'s id is already admitted (e.g. a dropped
     * joiner reconnects mid-window and re-broadcasts [AdmitMessage.Hello]), this
     * refreshes the roster entry but does **not** re-emit [MembershipEvent.Joined]
     * or restart the detector — the existing per-peer detector is still alive and
     * recovers on its own via [PartitionEvent.PeerRecovered] when frames resume.
     * Restarting it would orphan the prior detector's coroutines (a leak).
     *
     * [returning] rides the `Joined`: a device let back in on its pass (#3222).
     */
    private fun addToRoster(member: Member, returning: ReturningMark? = null) {
        // Terminal-latch check, folded into the SAME lock critical section that mutates the roster.
        // Both callers ([admitNewMember], [handleWelcome]) hold [lock] across this, and [leave] flips
        // `closed` under the same lock — so a `closed == true` here is authoritative. Without this,
        // an in-flight admit (host: `scope.launch { handleProof }`, which [leave] does NOT cancel —
        // it is not the inbound-collect job) can re-register a peer AFTER the room went terminal,
        // resurrecting `_roster`/`_rosterPeers` and leaking a fresh detector (#1368; the
        // RoomHubSeam.deliver resurrection, #1364, one module over).
        if (closed) return
        val isReadmit = admittedById.containsKey(member.id)
        admittedById[member.id] = member
        // Same critical section as the admission itself, so the inbox exists before any frame from
        // this member can pass the isAdmittedPeer gate — incomingFrom holds from admission (#2802).
        // A re-admit keeps the inbox it already has.
        // No inbox at all when this room holds nothing: a consumer that never reads incomingFrom — a
        // joiner admitting its host, say — pays for none of it.
        if (memberInboxCapacity > 0) {
            memberInboxes.getOrPut(member.id) { MemberInbox(member.id, memberInboxCapacity) }
        }
        _roster.update { current -> current.filterNot { it.id == member.id }.toSet() + member }
        _rosterPeers.update { current -> current + member.id }
        if (!isReadmit) {
            emitEvent(MembershipEvent.Joined(member, returning))
            startDetector(member)
        }
    }

    /**
     * Remove [peerId]'s membership, if it has one. For a caller whose decision to remove was taken
     * in an earlier critical section, and so may remove a newer membership under the same id: a
     * caller deciding on one membership in particular uses [detachMember] under its deciding lock.
     */
    private fun removeFromRoster(peerId: PeerId, reason: LeaveReason) {
        lock.withLock { detachMember(peerId, reason) }?.close()
    }

    /**
     * **Under [lock].** Remove [peerId]'s membership and stop its detector, in the caller's critical
     * section, so the removal acts on the membership the caller's decision read and not on one
     * admitted after it under the same id. Null when [peerId] holds none: no duplicate `Left`.
     * The caller closes the returned inbox once it has released [lock].
     */
    private fun detachMember(peerId: PeerId, reason: LeaveReason): DetachedMember? {
        // The fan-out lanes are torn down in the SAME critical section that removes the member. That
        // reaps every lane minted while the peer WAS a member; what stops a new one appearing after
        // is the membership re-check in [admitLaneFor]/[relayLaneFor], not this line — the relay path
        // resolves its recipients under a SEPARATE lock acquisition, so an eviction can land between
        // the two and a check keyed only on `closed` would mint a lane for a peer already gone. The
        // two together give the invariant `lanes.keys ⊆ admittedById.keys` at every point the lock is
        // not held. If no admission is removed, no lane is discarded. See [discardLanes].
        val leaving = admittedById.remove(peerId) ?: return null
        provisionalEntries.values.forEach { it.remove(peerId) }
        // A member's detector goes with it, so none outlives the membership it watches.
        stopDetector(peerId)
        // So do its pass renewals (#3221): the next membership under the id starts its own.
        grantRenewals.remove(peerId)?.cancel()
        discardLanes(peerId)
        // Reaped with the member so a long-lived room does not accumulate an entry per peer
        // that ever left. refineWindow's Partitioned gate rejects an announcement for a gone member.
        episodeDetectedAtMs.remove(peerId)
        windowOpenedEpisodeMs.remove(peerId)
        // Pruned with the member, keeping `memberships.keys == admittedById.keys` (#3215). Its departure
        // is remembered with the last pass the host signed it, while that pass is good (#3222, #3745):
        // its device's return is announced under this id, and is let in on that pass even if it never
        // arrived. A takeover is not a departure: the device holds the seat still.
        val membership = memberships.remove(peerId)
        // Its roster Welcome, if not signed yet, now names a seat that is gone (#4123).
        membership?.rosterWelcome?.complete(RosterSigning.Gone)
        val lastPass = membership?.lastPass
        if (lastPass != null && reason !is LeaveReason.Superseded) {
            checkNotNull(departedMembers) { "only a host signs a pass" }.record(holderOf(leaving.key, leaving.persona), peerId, lastPass, clock().toEpochMilliseconds())
        }
        // A joiner's count of who the host named is cleared only by a new Hello, and a room that never
        // reconnects never says one, so it is pruned here too (#3615). It changes no rebuild: on a
        // joiner only a Welcome adds a member, and that Welcome names it again.
        namedSinceHello.remove(peerId)
        // A later admission gets a fresh inbox; close this admission's inbox outside the lock.
        val inbox = memberInboxes.remove(peerId)
        // Keep removal in the same critical section as admission and liveness updates. Otherwise
        // a Hello can re-admit this peer after the map removal, and these late publications erase
        // the new admission from both roster views while the frame gate still accepts it.
        _roster.update { current -> current.filterNot { it.id == peerId }.toSet() }
        _rosterPeers.update { current -> current - peerId }
        emitEvent(MembershipEvent.Left(peerId, reason))
        return DetachedMember(inbox)
    }


    private fun isAdmittedPeer(peerId: PeerId): Boolean = lock.withLock { admittedById.containsKey(peerId) }

    /**
     * Returns `true` if [peerId] is an admitted member.
     *
     * Used by [RoomChannelSeam] to filter incoming frames to admitted peers only.
     * Accepting a nullable [PeerId] matches [Swatch.sender], which is nullable.
     */
    internal fun isAdmitted(peerId: PeerId?): Boolean = peerId != null && lock.withLock { admittedById.containsKey(peerId) }

    /**
     * The peer this member has identified as its host, or `null` before identification.
     *
     * Exposed `internal` for tests and for the host-authoritative gates layered above the room; the
     * field itself stays `private var` and is only ever written under [lock].
     *
     * The identically-bodied `hostPeer()` on the anonymous [JoinerResumeHost] above is **not**
     * reusable here: that object is a private member of `resumeMachine`, which is null for a host
     * room, so it can neither be reached from outside nor answer for a host.
     */
    internal fun hostPeer(): PeerId? = lock.withLock { hostPeerId }

    /** **Test-visibility; joiner only.** Whether a direct `Welcome` answering this joiner's Hello has admitted it. */
    internal fun admittedForTest(): Boolean = admitted.isCompleted

    /** Test-visibility: the members a host `Welcome` has named since this joiner's latest Hello (#3615). */
    internal fun namedSinceHelloForTest(): Set<PeerId> = lock.withLock { namedSinceHello.toSet() }

    /** Test-visibility: whether this host is renewing [peerId]'s pass (#3221). */
    internal fun renewsPassForTest(peerId: PeerId): Boolean = lock.withLock { grantRenewals[peerId]?.isActive == true }

    /** Test-visibility: how many departed members this host still remembers (#3222). */
    internal fun departedRecordCountForTest(): Int = lock.withLock { checkNotNull(departedMembers) { "only a host records departures" }.size(clock().toEpochMilliseconds()) }

    /** Test-visibility: how many membership ids this host holds — one per current member (#3215). */
    internal fun heldMembershipCount(): Int = lock.withLock { memberships.size }

    // ── Application frame routing ─────────────────────────────────────────────

    private fun routeApplicationFrame(sender: PeerId, bytes: ByteArray) {
        val frame = RoomFrame(sender = sender, payload = bytes)
        _incoming.tryEmit(frame)
        holdForMember(frame)
    }

    /**
     * Offer [frame] to its sender's inbox ([incomingFrom]). Taken off the map under [lock], offered
     * outside it: the inbox resolves a full buffer itself without suspending, and the seam's reader routes
     * one frame at a time, so a sender's frames reach its inbox in arrival order.
     */
    private fun holdForMember(frame: RoomFrame) {
        lock.withLock { memberInboxes[frame.sender] }?.offer(frame)
    }

    override fun incomingFrom(member: PeerId): Flow<RoomFrame> {
        // A configuration error, not a race: this room was built to hold nothing, so there is no stream
        // to hand back. Completion would be the wrong answer — it reads as "that admission ended", which
        // a consumer acts on, and it would say so again on every call.
        check(memberInboxCapacity > 0) {
            "incomingFrom(${member.value}) on a room built with memberInboxCapacity = 0, which holds no " +
                "per-member frames; read `incoming`, or build the room with a capacity"
        }
        // No inbox means no current admission — never admitted, already evicted, or `leave` closed them.
        // That is indistinguishable from an admission that just ended, so it reads the same: completion.
        return lock.withLock { memberInboxes[member] }?.claim() ?: emptyFlow()
    }

    // ── Room interface ────────────────────────────────────────────────────────

    /**
     * Broadcast [bytes] to all admitted members.
     *
     * On a star fabric a spoke's frame reaches only the host, so once this member's roster diverges
     * from what the transport can address, the frame is wrapped and **relayed via the host**
     * (#1994). [RoomChannelSeam] uses the same routing through [broadcastChannel], after adding
     * its channel header. Raw application bytes are checked before reaching that shared route.
     *
     * Silent no-op when the room is terminal (after [MembershipEvent.HostLost] or [leave]).
     *
     * **Lossy without error, relayed or not — this call never throws [PeerNotConnected], and never
     * throws [us.tractat.kuilt.core.PayloadTooLarge] either.** An unresolvable destination is
     * dropped with a debug log; a payload whose encoded frame will not fit the fabric is dropped by
     * [oversizeOrNull] — **counted in [oversizeFramesDropped] and warned once**, because that one
     * never heals on its own; a torn or wedged recipient's send is dropped by
     * [runRelayForwardWriter]; and if the relay hop itself is unreachable — the host gone from
     * [Seam.peers] while the roster still holds it — the frame degrades to a best-effort direct
     * [Seam.broadcast], which on a spoke that has lost its host link reaches nobody. (That degrade
     * is size-safe by construction: the raw payload is strictly smaller than the envelope that just
     * cleared the ceiling.)
     *
     * That last case is not a narrow window. [runJoinerTornWatcher] responds to [SeamState.Torn] by
     * attempting a reconnect and does **not** set `hostLost`, so it spans the whole reconnect window
     * (60 s by default), and it fires on a plain **2-peer** room too: the host leaving [Seam.peers]
     * diverges the roster, and the relay branch would then try to relay through the very peer it
     * cannot reach. Before #1994 that was a silent no-op, and it must stay one — a `Quilter`'s
     * timer-driven broadcast that threw here would kill the coroutine that drives anti-entropy,
     * which is precisely the mechanism that heals the gap once the host returns.
     *
     * Contrast [sendTo], which is addressed and therefore **does** report an unreachable hop.
     *
     * @throws ReservedRoomPrefix if a non-terminal room would classify [bytes] as protocol traffic.
     */
    override suspend fun broadcast(bytes: ByteArray) {
        if (lock.withLock { hostLost || closed }) return
        refuseReservedPrefix(bytes)
        broadcastFrame(bytes)
    }

    internal suspend fun broadcastChannel(subId: Short, payload: ByteArray) {
        broadcastFrame(RoomChannel.frame(subId, payload))
    }

    private suspend fun broadcastFrame(bytes: ByteArray) {
        val terminal = lock.withLock { hostLost || closed }
        if (terminal) return
        val host = relayHostOrNull()
        val frame =
            if (host == null) bytes else RelayEnvelope.encode(RelayEnvelope(selfId, RelayDest.Everyone, bytes))
        val tooLarge = oversizeOrNull(bytes.size, frame.size)
        if (tooLarge != null) {
            // Dropped, not thrown: this call is lossy-without-error by contract, and the caller
            // most likely to hit the ceiling is a Quilter's timer-driven anti-entropy broadcast,
            // which a throw would silently kill (#2047). Counted and warned-once all the same —
            // that Quilter would otherwise stop converging permanently and silently.
            recordOversizeDrop(
                reason = "payload-over-budget",
                to = null,
                sizeBytes = frame.size,
                ceilingBytes = seam.maxPayloadBytes,
            )
            return
        }
        if (host == null) return seam.broadcast(frame)
        try {
            seam.sendTo(host, frame)
        } catch (unreachable: PeerNotConnected) {
            // Caught rather than pre-checked `host in seam.peers.value`: the pre-check is a TOCTOU
            // race the send itself resolves authoritatively. Narrow by type — a wedged link throws
            // CancellationException instead, and that must still propagate.
            logger.debug {
                "room.relay.drop self=${selfId.value} to=${unreachable.peer.value} " +
                    "reason=relay-hop-unreachable dest=Everyone"
            }
            seam.broadcast(bytes)
        }
    }

    /**
     * Send [bytes] to one specific admitted member, relaying via the host when the transport cannot
     * address that member directly — see [broadcast] for the routing rule.
     *
     * Silent no-op when the room is terminal (after [MembershipEvent.HostLost] or [leave]).
     *
     * **Reports an undeliverable hop, unlike [broadcast].** An addressed send that cannot be
     * delivered is reported: this is [Seam.sendTo]'s documented contract, and swallowing it would re-create #1994's own symptom
     * — silent non-delivery — at the send side. The two methods differ deliberately because their
     * contracts differ; a caller that wants best-effort semantics for an addressed send wraps this
     * in `runCatchingCancellable`.
     *
     * The frame is still lossy *after* the first hop: once the host has accepted the envelope, an
     * unresolvable destination or a wedged recipient is dropped with a debug log and nothing is
     * reported back. Only the hop this member performs itself can throw.
     *
     * @throws ReservedRoomPrefix if a non-terminal room would classify [bytes] as protocol traffic.
     * @throws PayloadTooLarge if the encoded frame will not fit the fabric — measured on the frame,
     *   so a direct send is charged no envelope and a relayed one is charged exactly what its own
     *   envelope cost. See [oversizeOrNull].
     * @throws PeerNotConnected if the hop this member must perform cannot be made. On a relayed
     *   send the peer it names is the **host** — the hop that actually failed — not [peer], which
     *   this member has no direct route to by construction.
     */
    override suspend fun sendTo(peer: PeerId, bytes: ByteArray) {
        if (lock.withLock { hostLost || closed }) return
        refuseReservedPrefix(bytes)
        sendFrameTo(peer, bytes)
    }

    internal suspend fun sendChannelTo(peer: PeerId, subId: Short, payload: ByteArray) {
        sendFrameTo(peer, RoomChannel.frame(subId, payload))
    }

    private fun refuseReservedPrefix(bytes: ByteArray) {
        val prefix = RoomFramePrefix.entries.firstOrNull { it.classifies(bytes) } ?: return
        throw ReservedRoomPrefix(prefix)
    }

    private suspend fun sendFrameTo(peer: PeerId, bytes: ByteArray) {
        val terminal = lock.withLock { hostLost || closed }
        if (terminal) return
        val host = relayHostOrNull()
        val frame =
            if (host == null) bytes else RelayEnvelope.encode(RelayEnvelope(selfId, RelayDest.One(peer), bytes))
        // Reported, not dropped: an addressed send names a peer, so an over-budget payload is
        // information the caller asked for — and it gets the budget rather than the fabric's own
        // frame error for framing it never asked for (#2047).
        val tooLarge = oversizeOrNull(bytes.size, frame.size)
        if (tooLarge != null) throw tooLarge
        if (host == null) return seam.sendTo(peer, frame)
        seam.sendTo(host, frame)
    }

    /**
     * The fabric's frame ceiling less what a relay envelope may cost — subtracted
     * **unconditionally**, whatever this member's current routing is.
     *
     * Keying the *published* budget on `relayHostOrNull() != null` would make it a TOCTOU trap:
     * routing flips the instant the roster diverges from [Seam.peers], so a caller that read a
     * mesh-sized budget and then sent could still be relayed, and overflow. A member entering its
     * reconnect window is enough to move it. The stable, conservative bound is the only one a
     * caller can act on — the same reasoning that has `RoutedRaftTransport` subtract its header
     * budget unconditionally. Pinned by `RelayPayloadBudgetTest`'s route-independence test, which
     * a route-conditional revision fails.
     *
     * ## Published conservatively, enforced exactly
     *
     * This number is what a caller may *rely* on; it is **not** the refusal threshold. Refusing
     * against it would charge the envelope to a **direct** send, where nothing wraps the payload —
     * so a full-mesh room on a 32 KiB fabric would silently stop delivering anything in
     * `(32 KiB − 256, 32 KiB]`, and any room on a fabric with a ≤ 256 B ceiling would deliver
     * nothing at all. [oversizeOrNull] therefore measures the **encoded frame**: stable promise,
     * exact refusal.
     *
     * The gap between the two is deliberate slack. A payload above this budget but still fitting
     * the wire is delivered rather than refused — the budget under-promises, which is the safe
     * direction.
     *
     * [RELAY_ENVELOPE_BUDGET] covers `PeerId`s of about 107 bytes each, and nothing in the library
     * bounds a `PeerId`. Past that the promise can over-reach: a payload at exactly this budget may
     * still overflow once wrapped. Because the refusal is measured on the frame, the consequence is
     * a typed [PayloadTooLarge] — **not** the fabric error that would tear the seam (#2047).
     *
     * `null` when the fabric names no ceiling: unknown, not unbounded.
     */
    override val maxPayloadBytes: Int?
        get() = seam.maxPayloadBytes?.let { (it - RELAY_ENVELOPE_BUDGET).coerceAtLeast(0) }

    /**
     * The refusal for a send whose encoded [frameBytes] overflows the fabric, or `null` if it fits.
     *
     * Measures what actually goes on the wire, so a **direct** send is charged nothing and a
     * relayed one is charged exactly what its envelope cost for *these two* peer ids — closing both
     * the silent-drop regression a fixed reservation caused on a full mesh and the long-`PeerId`
     * hole a fixed reservation could not cover. The reported budget is reconstructed the same way
     * (`ceiling − reserved`), so the caller is told a number that would have fitted.
     *
     * The cost is that the frame is encoded before it can be refused. That is inherent to an exact
     * check and is the right trade: the alternative refuses frames the fabric would have carried.
     */
    private fun oversizeOrNull(payloadBytes: Int, frameBytes: Int): PayloadTooLarge? {
        val ceiling = seam.maxPayloadBytes ?: return null
        if (frameBytes <= ceiling) return null
        val reserved = frameBytes - payloadBytes
        return PayloadTooLarge(payloadBytes, (ceiling - reserved).coerceAtLeast(0), reserved)
    }

    /**
     * The host to relay through, or `null` to send directly.
     *
     * Returns `null` — direct — in two cases:
     *
     * - **This member is the host.** Keyed on the role *explicitly*, not on the subset test below.
     *   A host does **not** always satisfy `rosterPeers ⊆ seam.peers`: a member inside its reconnect
     *   window stays in the roster while the transport has dropped it (#1557/#1614), so a host with
     *   one partitioned member would otherwise enter the relay branch and try to relay through
     *   itself. An earlier revision was saved from that only by [hostPeerId] being incidentally
     *   `null` on a host — which a plausible tidy-up would have broken.
     * - **The roster is a subset of what the transport can address**, i.e. a full mesh.
     *
     * **On a plain mesh the dominant divergence trigger is a transient partition, not a star.** The
     * subset test says nothing about topology: on a flat, fully-connected mesh the ordinary way for
     * it to fail is one member sitting in its reconnect window — still in the roster, already gone
     * from [Seam.peers] (#1557/#1614). That single peer routes **everyone's** traffic through the host
     * for the whole window (60 s by default), on a topology with no star in it. Rule I2 below makes
     * that deliberate rather than accidental — mixing hop counts is worse — but it means the relay's
     * cost model has to hold for a mesh under a routine transient drop, not only for a real star. It
     * is why the relay lanes are keyed per recipient (#2048): shared, one wedged spoke would have
     * throttled a whole mesh's data plane every time any member blinked.
     *
     * Otherwise **everything** relays, including frames to a peer that *is* directly reachable.
     * Keying [broadcast] on the roster subset but [sendTo] on the individual peer would, on a
     * partial mesh, give one destination two different hop counts — and a `Quilter`'s ack could
     * then overtake the delta it acknowledges.
     *
     * **A null [hostPeerId] here throws.** It is an invariant violation on a joiner, not a
     * degrade-quietly case: [handleWelcome] sets [hostPeerId] from the first accepted `Welcome`,
     * which necessarily precedes any co-member entering the roster, so a diverged roster with no
     * identified host means that invariant has already been broken upstream. Falling back to a
     * direct send would re-create #1994's own symptom — silent non-delivery — and hide the cause.
     */
    private fun relayHostOrNull(): PeerId? {
        if (_role.value == SessionRole.Host) return null
        val (roster, host) = lock.withLock { _rosterPeers.value to hostPeerId }
        if (roster.all { it in seam.peers.value }) return null
        return requireNotNull(host) {
            "relay required but no host identified — roster=${roster.map { it.value }} " +
                "seamPeers=${seam.peers.value.map { it.value }}; hostPeerId must be set by the " +
                "first accepted Welcome (see handleWelcome)"
        }
    }

    /**
     * Returns a [Seam] view scoped to channel [id].
     *
     * The returned [RoomChannelSeam] sources its peer set from [rosterPeers] (admitted
     * roster + self) and its inbound stream from [channelIncoming] — the union of the directly
     * delivered and the host-relayed channel frames — filtered to the sub-id derived from [id].
     * That union is what lets a channel view see a co-spoke's relayed frames while the per-peer
     * liveness detectors — which collect [rawIncoming] alone — do not (#1994; see
     * [channelIncoming], including why the union is made by its two producers rather than by a
     * combinator here). Idempotent: the same [Seam] instance is returned for each distinct [id].
     */
    override fun channel(id: String): Seam {
        val subId = RoomChannel.channelSubId(id)
        return lock.withLock {
            channelViews.getOrPut(subId) {
                RoomChannelSeam(room = this, subId = subId, sharedRaw = channelIncoming)
            }
        }
    }

    /**
     * **Test-visibility.** One attempt of the reconnect's Hello, as [JoinerResumeMachine.runReconnect]
     * makes it: a fresh Hello to the host alone, its challenge answered, and the host's answer to
     * that Hello — see [JoinerResumeMachine.resume]. `Room.resume` was the public way in until #3215
     * retired it; a reconnect is the room's own business now, and this is how a test drives one
     * attempt without first tearing the link. [ResumeResult.WindowClosed] on a host.
     */
    internal suspend fun sayHelloAgain(): JoinerOutcome =
        resumeMachine?.resume() ?: ResumeResult.WindowClosed

    /**
     * Drain the lanes as they stand on entry, then ask the seam. See [Room.flush].
     *
     * The order matters: a lane's writer hands a frame to [Seam.sendTo], so the seam's own barrier
     * covers that frame only if it is taken after the lane has passed it.
     */
    override suspend fun flush(timeout: Duration): FlushOutcome = flushWithin(timeout) {
        val laneWait = lock.withLock { if (hostLost || closed) null else laneWaitOnEntry() }
        when {
            laneWait == null -> FlushOutcome.Failed(IllegalStateException("room for ${selfId.value} has ended"))
            !lanesPassedBeforeTheSeamTore(laneWait) ->
                FlushOutcome.Failed(IllegalStateException("the fabric under room ${selfId.value} tore"))
            // A lane's wait also ends when its writer does. A member leaving is a good reason, but this
            // scope ending kills the writers with frames still queued, and the seam knows nothing of those.
            !scope.isActive -> FlushOutcome.Failed(IllegalStateException("room for ${selfId.value} has ended"))
            else -> seam.flush(Duration.INFINITE)
        }
    }

    /**
     * Mark every lane now, and return the wait for those marks. Callers must hold [lock]: what is
     * marked here is what this flush covers, so a lane's position has to be read at one moment.
     *
     * The relay target is read rather than marked, which needs no [lock] of its own: a forward stamped a
     * moment before this is enqueued a moment after, and waiting for it costs only a little longer.
     *
     * An admit lane's wait also watches its writer: [discardLanes] cancels a lane's queue, marker
     * included, when its member leaves the roster. A relay lane's writer reports the same by moving
     * [RelayLane.finished] to the end.
     */
    private fun laneWaitOnEntry(): suspend () -> Unit {
        val admitMarks = admitLanes.values.mapNotNull { lane ->
            val barrier = AdmitBarrier(CompletableDeferred())
            // The lane is unlimited, so this fails only on a lane that has already closed.
            if (lane.queue.trySend(barrier).isSuccess) barrier to lane.writer else null
        }
        val relayMarks = relayLanes.values.map { lane -> lane.finished to lane.nextSeq.value }
        return {
            admitMarks.forEach { (barrier, writer) ->
                select {
                    barrier.passed.onAwait {}
                    writer.onJoin {}
                }
            }
            relayMarks.forEach { (finished, target) -> finished.first { it >= target } }
        }
    }

    /**
     * `true` once the lanes pass their marks; `false` if the seam tears first.
     *
     * A lane's send can be parked in a seam that has torn, and the lane holds on until that send's own
     * budget runs out, up to `reconnectWindow + timeout`. That is no reason to keep a caller waiting
     * for an answer the tear has already settled.
     */
    private suspend fun lanesPassedBeforeTheSeamTore(laneWait: suspend () -> Unit): Boolean = coroutineScope {
        val tore = async { seam.state.first { it is SeamState.Torn } }
        val passed = async { laneWait() }
        select<Boolean> {
            tore.onAwait { false }
            passed.onAwait { true }
        }.also { currentCoroutineContext().cancelChildren() }
    }

    override suspend fun leave(reason: LeaveReason): Unit = leave(reason, closeCause = null)

    /** Completed once the first [leave] has ended this room, for every other call to wait on. */
    private val left = CompletableDeferred<Unit>()

    /** Marks a coroutine as inside this room's ending, so a [leave] it makes does not wait for itself. */
    private inner class Leaving : AbstractCoroutineContextElement(leavingKey)

    /** One per room: ending one room can leave another, whose own marker must not hide this one's. */
    private val leavingKey = object : CoroutineContext.Key<CoroutineContext.Element> {}

    /** What the first [leave] took charge of when it set [closed]. */
    private class Ending(val announce: Boolean, val jobs: List<Job>, val detectorJobs: List<Job>)

    /**
     * [leave], closing the seam on [closeCause] when [reason] is an [LeaveReason.Error] and there is one.
     *
     * **The first call ends the room, and nothing stops it part way** (#3043). [closed] makes every later call
     * leave the work to this one, so a cancellation let in here would strand a live seam behind a closed room
     * for good. So the ending is shielded, and its one step that waits on a peer, the `Goodbye`, is bounded.
     * Any other call waits for it, except one made on the same coroutine from inside it: a seam's close may
     * call back into the room. A close that hops to another coroutine and waits there for a [leave] is not
     * recognised, and waits for itself ([Seam.close] warns implementers).
     *
     * A cancellation that arrives meanwhile is told to the caller: to the first call once the room has ended,
     * to a waiting one at once. One that was there already is not, whichever call it is: such a caller is a
     * teardown path with cleanup of its own to go on with, and it knows.
     *
     * When the seam's close throws, the first call throws that and a waiting one returns normally.
     */
    private suspend fun leave(reason: LeaveReason, closeCause: Throwable?) {
        val ending = lock.withLock { if (closed) null else beginEnding(reason) }
        val callerWasActive = currentCoroutineContext().isActive
        if (ending == null) {
            when {
                currentCoroutineContext()[leavingKey] != null -> Unit
                callerWasActive -> left.await()
                else -> withContext(NonCancellable) { left.await() }
            }
            return
        }
        try {
            withContext(NonCancellable + Leaving()) { end(ending, reason, closeCause) }
        } finally {
            left.complete(Unit)
        }
        if (callerWasActive) currentCoroutineContext().ensureActive()
    }

    /** Flip [closed] and take what must be cancelled. Caller holds [lock]. */
    private fun beginEnding(reason: LeaveReason): Ending {
        closed = true
        return Ending(
            announce = _role.value == SessionRole.Joiner && reason is LeaveReason.Normal,
            jobs = loopJobs + listOfNotNull(
                resumeMachine?.inFlightReconnectJob(),
                admitDeadlineJob,
            ),
            detectorJobs = detectors.values.map { it.job }.also { detectors.clear() },
        )
    }

    /**
     * Tell the host this joiner is leaving, for at most [goodbyeBudget]. Best-effort: a host that is not told
     * finds out from the link or its own heartbeat.
     *
     * The bound is what lets the seam close at all when a peer has stopped reading. The send then waits
     * behind a full outbox, or the flush behind the send, and only closing the seam frees it. It works by
     * cancelling them, so a seam whose send ignores cancellation holds the leave up for as long as that send takes.
     */
    private suspend fun sayGoodbye() {
        // Shielded, so whatever arrives here is the send's own failure and not a cancellation of ours.
        try {
            withTimeoutOrNull(goodbyeBudget) {
                seam.broadcast(AdmitMessage.encode(AdmitMessage.Goodbye))
                // The close that follows loses whatever the seam still has queued, this frame included.
                seam.flush(Duration.INFINITE)
            }
                ?: logger.info { "room.goodbye.dropped self=${selfId.value} budget=$goodbyeBudget: the seam did not take it" }
        } catch (failure: Throwable) {
            logger.debug { "room.goodbye.failed self=${selfId.value}: $failure" }
        }
    }

    /**
     * How long [sayGoodbye] may hold up a leave. [HeartbeatConfig.interval], as [relaySendBudget] is: far
     * above what a link that is moving needs to take one frame, and shorter than the host takes to miss us.
     * Never above [MAX_GOODBYE_BUDGET], since an app may ping hourly and nobody can cancel this wait.
     */
    private val goodbyeBudget: Duration get() = minOf(heartbeatConfig.interval, MAX_GOODBYE_BUDGET)

    /** The rest of [leave], run once and shielded. */
    private suspend fun end(ending: Ending, reason: LeaveReason, closeCause: Throwable?) {
        // Resolve any in-flight resume as WindowClosed — the room is terminal, so its reply can
        // never arrive; without this, every caller awaiting the flight (#1280) hangs forever.
        // Taken after `closed` is set, so no new flight can install.
        resumeMachine?.takePendingFlight()?.complete(ResumeResult.WindowClosed)
        // Announce a graceful leave on the still-live seam before tearing it down, so the
        // host evicts with Normal rather than treating the close as a transport drop.
        if (ending.announce) sayGoodbye()
        // Close EVERY fan-out lane rather than cancelling its writer (#1781, per-recipient since
        // #2048), so each [runAdmitFanOutWriter] / [runRelayForwardWriter] completes when its lane
        // drains instead of dying mid-item. Anything already enqueued MAY still be attempted,
        // best-effort, before the seam tears — but do not read that as a guarantee: the writers are
        // separate coroutines and `seam.close` below is reached without necessarily yielding to them,
        // so in practice they typically do not resume until the seam is already `Torn` and their
        // remaining sends fail fast. That matches the pre-existing behaviour, where [leave] never
        // cancelled the per-call `scope.launch`es either.
        //
        // No lane can leak past this point: `closed` was set under [lock] above, and both
        // [admitLaneFor] and [relayLaneFor] refuse to mint a lane once it is set — so the maps are
        // frozen by the time this second critical section reads them, and clearing them here means a
        // room that somehow re-entered [leave] cannot double-close. A `trySend` that raced the gate
        // fails against a closed channel instead of throwing at its caller.
        val lanesToDrain = lock.withLock {
            (admitLanes.values.map { it.queue } + relayLanes.values.map { it.queue })
                .also { admitLanes.clear(); relayLanes.clear() }
        }
        lanesToDrain.forEach { it.close() }
        // A terminal room has ended every admission, so it lists nobody, and it says so BEFORE it
        // completes the incomingFrom readers: "reader completed, peer still listed" means a newer
        // admission and nothing else, exactly as in [detachMember], and a reader resumed by the
        // close below reads the roster at that instant (#2822). `closed` is already set, so
        // addToRoster cannot open another inbox or relist anyone behind this. No Left: nobody left.
        lock.withLock {
            admittedById.clear()
            episodeDetectedAtMs.clear()
            windowOpenedEpisodeMs.clear()
            // With the members it belongs to, keeping `memberships.keys == admittedById.keys`.
            memberships.values.forEach { it.rosterWelcome.complete(RosterSigning.Gone) }
            memberships.clear()
            grantRenewals.values.forEach { it.cancel() }
            grantRenewals.clear()
            supersededIds.clear()
            departedMembers?.clear()
            _roster.value = emptySet()
            _rosterPeers.value = setOf(selfId)
            memberInboxes.values.toList().also { memberInboxes.clear() }
        }.forEach { it.close() }
        ending.jobs.forEach { it.cancel() }
        reader.stop()
        ending.detectorJobs.forEach { it.cancel() }
        seam.close(
            when (reason) {
                is LeaveReason.Normal -> CloseReason.Normal
                is LeaveReason.Error -> CloseReason.Error(closeCause ?: RuntimeException(reason.message))
                is LeaveReason.PartitionExpired, is LeaveReason.Superseded, is LeaveReason.Unobserved -> CloseReason.Normal
            },
        )
    }
}

/**
 * A thin [Seam] view that presents only frames from [targetPeerId] via [rawIncoming].
 *
 * [HeartbeatPartitionDetector] subscribes to [incoming] to process pings/pongs for
 * a specific peer. Since [Seam.incoming] is a channel-backed flow (single-consumer),
 * we cannot let every detector collect it directly. Instead, [SeamRoom.receive]
 * fans each inbound swatch to [rawIncoming] (a [MutableSharedFlow]) and each
 * [PerPeerSeam] filters to its assigned [targetPeerId].
 *
 * [broadcast] and [sendTo] delegate to [delegate] unchanged.
 * [close] is a no-op — the [PerPeerSeam] does not own the link lifecycle.
 *
 * `internal` (not `private`) so [us.tractat.kuilt.session.election.SeamElectionLobby] can reuse the
 * one impl for its lobby-phase [HeartbeatPartitionDetector]s (#1480) rather than forking it.
 */
internal class PerPeerSeam(
    private val delegate: SendOnlySeam,
    private val targetPeerId: PeerId,
    private val rawIncoming: MutableSharedFlow<Swatch>,
) : Seam {
    override val selfId: PeerId get() = delegate.selfId
    override val peers: StateFlow<Set<PeerId>> get() = delegate.peers
    override val state: StateFlow<SeamState> get() = delegate.state

    override val incoming: Flow<Swatch>
        get() = rawIncoming.filter { it.sender == targetPeerId }

    override suspend fun broadcast(payload: ByteArray): Unit = delegate.broadcast(payload)
    override suspend fun sendTo(peer: PeerId, payload: ByteArray): Unit = delegate.sendTo(peer, payload)
    override suspend fun flush(timeout: Duration): FlushOutcome = delegate.flush(timeout)

    /** No-op — lifecycle is owned by [SeamRoom], not this view. */
    override suspend fun close(reason: CloseReason) = Unit
}

/**
 * Zero-lag `StateFlow<TransportCapability>` → `StateFlow<FabricAvailability>` projection, backing
 * [SeamRoom.localFabric]. Scope-free: it owns no coroutine and stores no copy, so it cannot lag
 * [Seam.capability] the way a `stateIn`/mirrored `MutableStateFlow` would.
 *
 * Mirrors `:kuilt-core`'s `internal MappedStateFlow`, which `:kuilt-session` cannot see. It differs
 * in one respect that matters: that class requires an *injective* transform, and
 * `TransportCapability → availability` is not (a role-only change leaves the availability equal).
 * Conflation is therefore restored explicitly per collector, so this satisfies the [StateFlow]
 * contract that equal consecutive values are never emitted.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class MappedAvailability(
    private val source: StateFlow<TransportCapability>,
) : StateFlow<FabricAvailability> {
    override val value: FabricAvailability get() = source.value.availability
    override val replayCache: List<FabricAvailability> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<FabricAvailability>): Nothing {
        // `last` is confined to this collect call, which the source drives sequentially.
        var last: FabricAvailability? = null
        source.collect { capability ->
            val next = capability.availability
            if (next != last) {
                last = next
                collector.emit(next)
            }
        }
    }
}
