package us.tractat.kuilt.websocket

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.session.LeaveReason
import us.tractat.kuilt.session.Principal
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomHost
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamHostRoomFactory
import us.tractat.kuilt.session.admit.HostAdmission

private val log = KotlinLogging.logger("us.tractat.kuilt.websocket.KtorRoomHost")

/**
 * Ktor-bound WebSocket [Room] host. Mounts a server-side WS route on
 * [application] at [path] via an internal [KtorServerLoom] and forwards every
 * accepted connection to [start]'s `onRoom` callback as its own [Room].
 *
 * Lives in `:kuilt-websocket/jvmAndAndroidMain`, next to [KtorServerLoom]:
 * the Ktor server engine (Netty on JVM, CIO on Android) is provided by the
 * embedded-server caller, not by this class.
 *
 * **Multi-room lifecycle.** Unlike a single-room host such as
 * [us.tractat.kuilt.session.LoomRoomHost], each accepted WebSocket connection is its own
 * two-peer [Room]. The accept loop drains as many rooms as clients arrive,
 * greeting each and running its `onRoom` in a child coroutine, so no client waits
 * for another. Rooms come to `onRoom` in the order in which their greetings end, which need not be the order in which
 * the clients connected.
 *
 * **Nothing a device held in one connection's room brings it back over the next.** Each room is
 * built with a fresh [us.tractat.kuilt.session.Room.roomId], and a client that reconnects arrives on
 * a new connection, so in a new room. The seat its old room holds for it is held where nothing can
 * reach it again, and ends when its hold does. A pass on [us.tractat.kuilt.session.admit.GrantReach.ThisRoom]
 * names the old room's id, so the new room calls it `WrongScope` and asks the [HostAdmission] policy
 * about the device as a newcomer. A device that must come back without being asked needs a pass on
 * [us.tractat.kuilt.session.admit.GrantReach.AnyRoomOfIssuer], which every room this host accepts
 * trusts, since they share one device key. Even then the new room has no record of the old one: the
 * return's [us.tractat.kuilt.session.ReturningMark.previousId] is null, and a renewal the old link
 * lost is not honoured, so the device comes back on the pass it holds.
 *
 * **One device key for every room.** Every room this host accepts is hosted by the same server, so
 * they all share the one [DeviceKeyStore] it is given. A process that runs several servers — a
 * cluster test, say — gives each its own store, because each server is its own device.
 *
 * **One admission for every room, too.** Every accepted connection is a room this server hosts, so
 * each asks the same [HostAdmission] about its newcomer: see [us.tractat.kuilt.session.RoomFactory.host].
 *
 * **A principal names the connection, not the peer id.** The principal a `principalExtractor`
 * derives describes the one connection its room rides, and since no two connections share a room,
 * no other connection can take that room's peer id over. That is a property of one room per
 * connection, not of attestation: a hub that serves many connections in one room has to refuse a
 * second principal the id of a live one (#3790; see [us.tractat.kuilt.core.RoomHubSeam]).
 *
 * **Tell clients [advertisedPeerId], not always `serverPeerId`.** A room acting as a persona, or an
 * ephemeral persona, presents the peer id derived from its key and [pattern], not `serverPeerId`. A
 * client is told the host's id by its [WebSocketAdvertisement.serverPeerId], and refuses a host that greets it
 * by any other. [advertisedPeerId] is that id for the [ActAs] the `actAs` provider answers.
 */
public class KtorRoomHost internal constructor(
    private val path: String,
    private val serverPeerId: PeerId,
    private val pattern: Pattern,
    private val loom: Loom,
    private val nextClient: suspend () -> ClientLoom,
    private val deviceKeyStore: DeviceKeyStore,
    private val actAs: suspend () -> ActAs,
    private val admission: HostAdmission,
) : RoomHost {
    private constructor(
        path: String,
        pattern: Pattern,
        server: KtorServerLoom,
        deviceKeyStore: DeviceKeyStore,
        actAs: suspend () -> ActAs,
        admission: HostAdmission,
    ) : this(path, server.selfPeerId, pattern, server, server::nextClient, deviceKeyStore, actAs, admission)

    /**
     * Production constructor. Pre-constructs a [KtorServerLoom] synchronously
     * so the WebSocket route is mounted on [application] before any client
     * tries to connect. Deferring into [start]'s launched coroutine would
     * race-condition route registration against early connecting clients.
     *
     * [deviceKeyStore] holds this server's key. It is required: see
     * [us.tractat.kuilt.session.SeamRoomFactory] for why, and what to pass. [actAs] says who each
     * accepted room speaks as; it is required, and a server with no personas
     * passes `{ ActAs.Device }`. It is read once per room, when that room's client has said its Hello, and several
     * reads may run at once. The client waits for the answer, and for the key store's, for up to 10 s in all. Then it is
     * turned away, and an answer that comes later makes no room. A read that never ends is not cancelled, so bound a read
     * that can hang. [admission] decides who each accepted room lets in.
     *
     * [serverPeerId] is the id a room acting as the device presents. A room acting as a persona
     * presents its own, so advertise [advertisedPeerId] rather than [serverPeerId] itself.
     */
    public constructor(
        application: Application,
        path: String,
        serverPeerId: PeerId,
        pattern: Pattern,
        deviceKeyStore: DeviceKeyStore,
        actAs: suspend () -> ActAs,
        admission: HostAdmission,
        principalExtractor: suspend (ApplicationCall) -> Principal? = { null },
    ) : this(
        path = path,
        pattern = pattern,
        server = KtorServerLoom(application, path, serverPeerId, principalExtractor = principalExtractor),
        deviceKeyStore = deviceKeyStore,
        actAs = actAs,
        admission = admission,
    )

    private val startMutex = Mutex()
    private var started = false

    /**
     * The id a client must be told, as [WebSocketAdvertisement.serverPeerId], to be admitted to a room
     * this host accepts while acting as [actAs]: the id [SeamHostRoomFactory.derivedPeerId] gives for a
     * persona or an ephemeral persona over this host's pattern, and `serverPeerId` for the device.
     * Always the plain `kp-` form: this host accepts links rather than dialling a hub with a proof,
     * so its loom does not say its ids are keyed.
     *
     * Pass the [ActAs] this host's `actAs` provider answers. The provider is read once per accepted
     * room, so a host whose provider answers differently from room to room presents a different id in
     * each, and no one advertisement names them all: keep it answering one [ActAs] while clients dial
     * an advertisement made from this.
     *
     * @throws IllegalArgumentException as [SeamHostRoomFactory.derivedPeerId], for a pattern whose names
     *   are too long to derive over.
     */
    public fun advertisedPeerId(actAs: ActAs): PeerId = SeamHostRoomFactory.derivedPeerId(actAs, pattern, loom) ?: serverPeerId

    /**
     * Run the accept loop. It takes each client that has said its Hello, and goes back for the next at once. The
     * client's greeting, its [Room] and [onRoom] run in a child coroutine of its own. The loop runs until the calling
     * scope is cancelled or this host itself fails.
     *
     * **Error signalling.** A client that fails in its greeting, or is gone before it, is turned away with a line in the log, and that is no
     * failure of the host. A failure to make a room that is not the client's, such as one from the `actAs` provider or the
     * key store, is logged and rethrown: every room this host still serves is left, and [start] throws it to the caller,
     * who decides whether to start another host or surface the error.
     *
     * An [Exception] from [onRoom] is logged, that room is left, and the host goes on. An [Error], such as running out of
     * memory, ends the host as its own failure does.
     *
     * [CancellationException] (structured-concurrency cancellation) propagates
     * unchanged, as required.
     *
     * @throws IllegalStateException if called while already running.
     */
    override suspend fun start(onRoom: suspend (Room) -> Unit) {
        startMutex.withLock {
            check(!started) { "KtorRoomHost.start already running" }
            started = true
        }
        log.info { "ws.room.start path=$path sessionName=${pattern.sessionName}" }
        coroutineScope {
            val rooms = this
            while (true) {
                val client = nextClient()
                // Not in the child's own `finally`: a child that is cancelled before it starts never gets there.
                launch { serve(client, rooms, onRoom) }.invokeOnCompletion { client.letGo() }
            }
        }
    }

    private suspend fun serve(client: ClientLoom, rooms: CoroutineScope, onRoom: suspend (Room) -> Unit) {
        val room = roomWith(client, rooms) ?: return
        try {
            onRoom(room)
        } catch (e: CancellationException) {
            // Load-bearing, unlike the same arm in [us.tractat.kuilt.session.LoomRoomHost]
            // (which had no swallowing arm and so removed it as a no-op). Here the
            // `catch (Exception)` below WOULD swallow it — CancellationException is an
            // IllegalStateException on the JVM — turning a structured-concurrency cancel
            // into a logged warning. This arm is the only thing keeping that from happening.
            throw e
        } catch (e: Exception) {
            // Not an Error, which ends the host: see [start].
            log.warn(e) { "ws.room.onRoom failure: ${e.message}" }
        } finally {
            leaveShielded(room)
        }
    }

    /** The room with [client] in it, or `null` if the client failed in its greeting, which its loom has logged. */
    private suspend fun roomWith(client: ClientLoom, rooms: CoroutineScope): Room? =
        try {
            SeamHostRoomFactory.systemClock(loom = client, scope = rooms, deviceKeyStore = deviceKeyStore, actAs = actAs)
                .host(pattern, admission = admission)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ClientTurnedAwayException) {
            null
        } catch (e: Throwable) {
            log.warn(e) { "ws.room.accept failure: ${e.message}" }
            throw e
        }

    /**
     * Leave [room] on the way out of its accept-loop child — shielded, because the leave
     * may otherwise never happen.
     *
     * **`NonCancellable` is for whatever [Room] this host is handed.** Two paths reach this `finally`
     * on an **already-cancelled** coroutine, and both are ordinary: cancelling the calling scope, which
     * is this host's entire documented shutdown ([close] is a no-op and says so); and a non-cancellation
     * accept failure, which [start] rethrows, failing the enclosing `coroutineScope` and cancelling every
     * sibling room handler with it. [Room.leave] is a suspending call into the transport — the WebSocket
     * close handshake suspends — so a room that does not shield its own leave throws at that suspension
     * point when unshielded here, and the leave never completes: no `LeaveReason.Normal`, no `Seam.close`,
     * and every room the server was hosting silently vanishes off the fabric instead of departing, leaving
     * peers to time it out as a transport drop (#2286). kuilt's own room does shield it (#3043), and gives a
     * caller that was already cancelled the whole leave, but [Room] is an interface anyone may implement.
     * The same idiom, for the same reason, is in `NwLoom.discardUnreturnedSeam` and
     * `CompositeSeam.discardOrphanedPly`.
     *
     * That bug was specific to those two paths: `onRoom` returning normally, or throwing into the
     * swallowing `catch` above, both reach this `finally` uncancelled, where the leave already worked.
     * That is what made the site look safe on inspection.
     *
     * `try` / `catch (Throwable)` rather than `runCatchingCancellable`: inside the shield this block's Job
     * is [NonCancellable], so there is no cancellation of ours left to preserve, and every throwable
     * arriving here — including a [CancellationException] a `withTimeout`-bounded `leave` minted itself,
     * which [Room.leave]'s contract forbids but a library cannot assume a consumer honours — is this one
     * leave's failure. `runCatchingCancellable` would rethrow exactly that case, aborting the cleanup the
     * shield exists to guarantee.
     */
    private suspend fun leaveShielded(room: Room) {
        withContext(NonCancellable) {
            try {
                room.leave(LeaveReason.Normal)
            } catch (failure: Throwable) {
                log.debug { "ws.room.leave-failed path=$path sessionName=${pattern.sessionName} failure=$failure" }
            }
        }
    }

    /**
     * No-op. Lifecycle is owned by the calling [kotlinx.coroutines.CoroutineScope]:
     * cancelling the scope tears [start] down via structured concurrency.
     */
    override fun close(): Unit = Unit
}
