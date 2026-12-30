package us.tractat.kuilt.websocket

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.checkNotUnderTestDispatcher
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Hello
import us.tractat.kuilt.core.fabric.HelloAbsentException
import us.tractat.kuilt.core.fabric.HelloFormatException
import us.tractat.kuilt.core.fabric.HelloSelfConnectionException
import us.tractat.kuilt.core.fabric.HelloUnexpectedPeerException
import us.tractat.kuilt.core.fabric.LinkNotOpenedException
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.forLog
import us.tractat.kuilt.session.withPrincipal
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import us.tractat.kuilt.core.CloseReason as SeamCloseReason

private val log = KotlinLogging.logger("us.tractat.kuilt.websocket.KtorServerLoom")

/**
 * Server-side [Loom] backed by Ktor WebSockets.
 *
 * Mounts a WebSocket route at [path] on the given [Application]. Each client that connects says a `Hello`, and then
 * waits for a [weave] (or [nextLink]), which answers it and returns the [Seam].
 *
 * **Who never reaches a weave.** A client that says nothing for 10 s, one whose first message is not a `Hello`, and
 * one that leaves while it waits. The first two are closed with the reason in the Close frame, and a line in the log. A kuilt from before 0.8 is such
 * a client, and so is any program that sends its own bytes first. None of them holds up the next client. One that does
 * not answer the Close has its socket cut 2 s later.
 *
 * **Weave often enough.** A client waits for its answer for 10 s in all, and gives up after that. From its Hello on, this
 * end gives it 10 s as well, for `principalExtractor` and for a weave to begin its greeting, and then closes it the same way.
 *
 * **Set your own `maxFrameSize`.** Ktor sets none by default, and holds as much memory as a frame's header names. Until a client
 * has said its Hello, this loom lowers the session's limit to the largest Hello, so a longer frame is refused by its
 * header, with 1009. So a program that sends a larger frame right behind its Hello, and does not wait for the answer, can be
 * refused too. No kuilt does that. The limit you gave your own `install(WebSockets)` is back after the Hello. It is also the only one for a
 * header that comes right behind the request, which Ktor can read before this loom has the session (#3145).
 *
 * **One weave is one client at a time.** It holds that client until the greeting is over, which is a round trip, and up to 10 s
 * for a client that greets and then goes silent. So a loop of weaves lets few clients in over a slow network. [links] greets
 * every client as it comes.
 *
 * **PeerId discovery:**
 *  - Server's [PeerId] is the one the weave's rendezvous chooses ([Rendezvous.selfId]), or else
 *    [selfPeerId], fixed at construction (defaults to a per-factory UUID). The client was told it by
 *    [WebSocketAdvertisement.serverPeerId], and refuses a server that greets it as anybody else. It does not say
 *    which id it was told. So connections go to weaves in the order they arrive: two weaves waiting at once
 *    under different ids can each be handed the other's client, and both links then fail. One id per loom keeps the
 *    pairing right, so hosting several ids at once needs one [KtorServerLoom], on its own [path], per id (#4182
 *    tracks handing a connection to the weave for the id it was told).
 *  - Client's [PeerId] is the one in the `?peer=<id>` query parameter, which [KtorClientLoom] sends. A `Hello` that
 *    names another is refused: whatever looked at the request saw the id in the URL. With no `peer=` it is the
 *    `Hello`'s.
 *  - That id is the client's say-so. A principal from `principalExtractor` vouches for the
 *    connection, never for the id it announced: each accepted connection is its own seam, so
 *    nothing here maps an id across connections. A hub does, and refuses a live peer's id to a
 *    connection attested as someone else (#3790; see [us.tractat.kuilt.core.RoomHubSeam]).
 */
@OptIn(CoreInternalApi::class)
public class KtorServerLoom internal constructor(
    application: Application,
    private val path: String,
    public val selfPeerId: PeerId,
    private val dispatcher: CoroutineDispatcher,
    private val pingPeriod: Duration,
    private val principalExtractor: suspend (ApplicationCall) -> Principal?,
    private val connectivity: ConnectivityObserver,
    private val linkSettings: LinkSettings,
) : Loom {
    /**
     * @param dispatcher Scheduler for each per-connection seam's read/write loops; the loom
     *   confines it to a single thread via `limitedParallelism(1)`. It has to be a real one, in tests too, since the
     *   sockets are real: a `kotlinx.coroutines.test.TestDispatcher` is refused by name. For a test on virtual time
     *   use a [us.tractat.kuilt.core.InMemoryLoom].
     * @param pingPeriod WebSocket ping period. A ping unanswered past the pong timeout (which tracks
     *   this value) tears the session down, so a **half-open** link — silently dead TCP, no FIN/RST —
     *   is detected in ~2×[pingPeriod] rather than the multi-minute TCP-RTO window, promptly and
     *   symmetrically on both ends. Defaults to [DEFAULT_PING_PERIOD]. **The client must also enable
     *   pings** (`install(WebSockets) { pingInterval = … }`) for its own half-open detection.
     *   **Trap:** if the host [Application] pre-installed the `WebSockets` plugin without a ping period,
     *   this value silently does not apply (Ktor installs the plugin once) — a loud warning is logged;
     *   configure `pingPeriod` on your own install in that case.
     * @param principalExtractor Derives a host-verified [Principal] from the accepting
     *   [ApplicationCall] (e.g. `call.principal<MyAuth>()?.let { Principal(it.id) }`). Runs in
     *   the WebSocket accept handler, where auth has already run, and the result rides the
     *   connection through to the admitted [us.tractat.kuilt.session.Member.principal], and to the
     *   [us.tractat.kuilt.session.admit.AdmissionRequest.principal] a host's policy decides a newcomer
     *   on — no out-of-band `peer → principal` map. Defaults to no attestation. It may suspend, to
     *   check a signature or ask a store, say. It runs after the client's Hello, and a slow one holds back that
     *   client and nobody else. It is cancelled when the client leaves, or has waited 10 s.
     * @param connectivity Live device-reachability observer driving every accepted [Seam]'s
     *   [Seam.capability] (#1725). Defaults to [UnobservedConnectivity], under which a seam reports the
     *   honest [FabricAvailability.Unknown] floor exactly as before. A server loom runs on JVM or
     *   Android only: on Android supply `androidConnectivityObserver(context)`; on the desktop JVM
     *   there is no portable observer and this is meant to be left unwired (see [ConnectivityObserver]).
     *   Note it reports **this host's** reachability, never a connected client's.
     */
    @OptIn(ExperimentalUuidApi::class)
    public constructor(
        application: Application,
        path: String,
        selfPeerId: PeerId = PeerId("server-${Uuid.random()}"),
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        pingPeriod: Duration = DEFAULT_PING_PERIOD,
        principalExtractor: suspend (ApplicationCall) -> Principal? = { null },
        connectivity: ConnectivityObserver = UnobservedConnectivity,
    ) : this(application, path, selfPeerId, dispatcher, pingPeriod, principalExtractor, connectivity, LinkSettings())

    /**
     * The **pre-connect** report — "can this fabric be attempted here", not "is the path up now".
     * See [KtorClientLoom.capability] for why [connectivity] feeds the seam rather than this (#1712).
     */
    override fun capability(): TransportCapability =
        webSocketCapability(RELAY_ROLES, connectivity.watchesPath(), sessionOfTwoFeatures())

    /**
     * Where a client that has said its Hello meets the weave that takes it. Nothing is held in it: a client that goes
     * away, or is not taken in time, leaves no trace. A link whose weave was cancelled in the act of taking it is let go.
     */
    private val greeted = Channel<GreetedClient>(Channel.RENDEZVOUS, onUndeliveredElement = { it.letGo() })

    init {
        checkNotUnderTestDispatcher(
            scope = CoroutineScope(dispatcher),
            typeName = "KtorServerLoom",
            substitute = "an InMemoryLoom",
            strict = true,
            expectVirtualTime = false,
        )
        installWebSocketsIfAbsent(application)
        application.routing {
            webSocket(path) {
                val client = hearHello() ?: return@webSocket hangUp()
                val seam = answered(client) ?: return@webSocket hangUp()
                // Keep the WebSocket handler alive while the woven seam has the remote peer.
                seam.peers.first { client.peerId !in it }
                letTheCloseOut()
            }
        }
    }

    /**
     * The client's Hello, or `null` once it is refused. It is read here and not in the weave, so that a client that says
     * nothing, or is not a kuilt of today, never reaches a weave and holds nobody up.
     */
    private suspend fun DefaultWebSocketServerSession.hearHello(): GreetedClient? {
        // First, before anything suspends: Ktor checks a frame's length against this limit when it reads the frame's
        // header, so it bounds only a header read after this. The link is made before, since it reports the host's own limit.
        val link = WebSocketConnection(this)
        val hostLimit = maxFrameSize
        maxFrameSize = minOf(hostLimit, Hello.MAX_BYTES.toLong())
        val announced = call.request.queryParameters[PEER_QUERY_PARAM]?.let { PeerId(it) }
        val hello = try {
            withTimeoutOrNull(linkSettings.greetingBound) { link.incoming.firstOrNull() ?: throw HelloAbsentException() }
        } catch (_: HelloAbsentException) {
            return left(announced, "it had not said its Hello")
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            return refuse(announced, CloseReason.Codes.PROTOCOL_ERROR, "not a kuilt Hello", failure)
        } finally {
            maxFrameSize = hostLimit
        } ?: return refuse(announced, CloseReason.Codes.VIOLATED_POLICY, "no Hello within ${linkSettings.greetingBound}")
        val peerId = try {
            Hello.decode(hello)
        } catch (failure: HelloFormatException) {
            return refuse(announced, CloseReason.Codes.PROTOCOL_ERROR, "not a kuilt Hello", failure)
        }
        if (announced != null && peerId != announced) {
            return refuse(announced, CloseReason.Codes.VIOLATED_POLICY, "the Hello names another peer than ?$PEER_QUERY_PARAM=", HelloUnexpectedPeerException(announced, peerId))
        }
        return GreetedClient(peerId, link.after(hello))
    }

    /**
     * The seam of the weave that answered [client], or `null` if none did: the client has gone, or has waited as long as it
     * would itself. That one limit covers all that comes before the answer: who vouches for the client, the wait for a weave,
     * and whatever the one that took the client does first. The greeting that follows has a limit of its own.
     */
    private suspend fun DefaultWebSocketServerSession.answered(client: GreetedClient): Seam? {
        val stayed = withTimeoutOrNull(linkSettings.greetingBound) {
            unlessItLeaves {
                client.principal = principalExtractor(call)
                greeted.send(client)
                client.answering.await()
            }
        }
        client.withdraw()
        // A weave can begin in the instant that the time runs out or the client leaves, and then it has the client.
        if (client.answering.await()) return client.woven.await()
        return when (stayed) {
            null -> refuse(client.peerId, CloseReason.Codes.TRY_AGAIN_LATER, "nobody took the link within ${linkSettings.greetingBound}")
            false -> left(client.peerId, "it waited for a weave")
            true -> null
        }
    }

    /** Runs [work] while the client is there. False if it left first, and then [work] is cancelled. */
    private suspend fun DefaultWebSocketServerSession.unlessItLeaves(work: suspend () -> Unit): Boolean = coroutineScope {
        val working = async { work() }
        select {
            working.onAwait { true }
            closeReason.onAwait {
                working.cancel()
                false
            }
        }
    }

    /**
     * Ends the session of a client that is not let in, with [reason] unless it has been closed already. A client that does
     * not answer the Close is cut off after [CLOSE_GRACE]: Ktor would wait for the answer for ever.
     *
     * It is cut by throwing. After a handler that returns, Ktor flushes the socket first, and a client that reads nothing
     * holds that up for ever.
     */
    private suspend fun DefaultWebSocketServerSession.hangUp(reason: CloseReason = CloseReason(CloseReason.Codes.NORMAL, "")) {
        val session = coroutineContext.job
        withTimeoutOrNull(CLOSE_GRACE) {
            close(reason)
            session.join()
            letTheCloseOut()
        } ?: throw CancellationException("the client did not answer the Close within $CLOSE_GRACE")
    }

    /**
     * Returns once the Close of a session that is over is ahead of the end of this handler.
     *
     * Ktor sends a Close of its own, for a frame that is too large or breaks the protocol, and waits for no answer. Then the
     * handler is over at once, and its end closes the socket. Netty writes the Close on the socket's own thread. If the
     * handler runs on that thread too and never lets go of it, the socket is closed first, and the client is not told why
     * (#4945). [flush] waits until the Close is handed to Netty, and [yield] goes to the back of the queue, behind it.
     *
     * A client that reads nothing holds [flush] up. After a handler that returns, Ktor flushes anyway and is held up as
     * long, so its socket goes no later for this: when Netty's write timeout is over, 10 s unless the app sets another.
     */
    private suspend fun DefaultWebSocketServerSession.letTheCloseOut() {
        flush()
        yield()
    }

    /** [client] went away by itself, which is no fault of anybody's. */
    private fun left(client: PeerId?, meanwhile: String): Nothing? {
        log.info { "ws.link.left path=$path peer=${client.name()}: $meanwhile" }
        return null
    }

    private suspend fun DefaultWebSocketServerSession.refuse(client: PeerId?, code: CloseReason.Codes, why: String, cause: Throwable? = null): Nothing? {
        log.info { "ws.link.refused path=$path peer=${client.name()}: $why${cause?.let { " ($it)" }.orEmpty()}" }
        hangUp(CloseReason(code, why))
        return null
    }

    /**
     * Suspends until the next incoming WebSocket connection is established.
     * Returns a [Seam] for that connection, presenting [selfPeerId].
     *
     * One call lets one client in. A loop of calls lets clients in one after another, so each waits for the greetings
     * of those before it. A server with many clients collects [links].
     */
    public suspend fun nextLink(): Seam = nextLinkAs(selfPeerId)

    /**
     * Every client that connects while this is collected, each as a [Seam] that presents [selfPeerId].
     *
     * The greetings run side by side. So a client that is slow, or silent, holds up nobody else, and the seams come in
     * the order in which the greetings end.
     *
     * **Handle each seam in a coroutine of its own**: `links().collect { seam -> launch { handle(seam) } }`. While the
     * collector is busy with one, no other client is taken, and one that waits for 10 s is turned away.
     *
     * The collector has to close the seams it was given. One that it was not given when the collection ends is closed.
     *
     * **Collect this once.** A second collector is not refused: each client goes to one of the two. The same holds for a
     * [nextLink] or a [weave] that runs beside it.
     */
    public fun links(): Flow<Seam> = flow {
        val ready = Channel<Seam>(Channel.UNLIMITED)
        val unclaimed = ConcurrentHashMap.newKeySet<Seam>()
        try {
            coroutineScope {
                while (true) {
                    // One or the other: a collector that is busy in `emit` takes no client.
                    select {
                        ready.onReceive { seam ->
                            unclaimed -= seam
                            emit(seam)
                        }
                        greeted.onReceive { client ->
                            launch {
                                val seam = greetOrNull(client, selfPeerId) ?: return@launch
                                unclaimed += seam
                                ready.trySend(seam)
                            }.invokeOnCompletion { client.letGo() }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { unclaimed.forEach { it.close(SeamCloseReason.Normal) } }
        }
    }

    /**
     * The next client that has said its Hello, as a [Loom] with that one client in it. This is one quick step. The
     * greeting is in the [weave] of what it returns, so whoever runs each of those in a coroutine of its own has no client
     * wait for another.
     */
    internal suspend fun nextClient(): ClientLoom = OneClientLoom(greeted.receive())

    private inner class OneClientLoom(private val client: GreetedClient) : ClientLoom {
        override fun capability(): TransportCapability = this@KtorServerLoom.capability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = weaving(rendezvous) { greet(client, it) }

        override fun letGo() = client.letGo()
    }

    /**
     * Establishes a [Seam]:
     * - [Rendezvous.New] — as [nextLink], presenting [Rendezvous.selfId] when it chooses one; the
     *   [us.tractat.kuilt.core.Pattern] is accepted for [Loom] compatibility but is not used. The
     *   client is told the server's id by its [WebSocketAdvertisement], so an advertisement for a
     *   chosen id names that id. The weave takes the next connection to arrive, whatever id its
     *   client was told, so one loom serves one id at a time (see [KtorServerLoom]).
     * - [Rendezvous.Existing] — not supported on the server loom; throws [UnsupportedOperationException].
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam = weaving(rendezvous) { nextLinkAs(it) }

    private suspend fun weaving(rendezvous: Rendezvous, link: suspend (selfId: PeerId) -> Seam): Seam =
        when (rendezvous) {
            is Rendezvous.New -> link(rendezvous.selfId ?: selfPeerId)
            is Rendezvous.Existing ->
                throw UnsupportedOperationException(
                    "KtorServerLoom does not join advertisements. " +
                        "Use KtorClientLoom.join(WebSocketAdvertisement) for the client side.",
                )
        }

    /** The next client that opens a link with [selfId]. One that fails in its greeting is let go, and the next one is taken. */
    private suspend fun nextLinkAs(selfId: PeerId): Seam {
        while (true) greetOrNull(greeted.receive(), selfId)?.let { return it }
    }

    private suspend fun greetOrNull(client: GreetedClient, selfId: PeerId): Seam? =
        try {
            greet(client, selfId)
        } catch (_: ClientTurnedAwayException) {
            null
        }

    /**
     * This end's half of the greeting. Only the weave knows the id this end presents, so it is here and not with the Hello.
     *
     * @throws ClientTurnedAwayException if the client failed in it, or is not waiting any more.
     */
    private suspend fun greet(client: GreetedClient, selfId: PeerId): Seam {
        if (!client.beginAnswer()) throw ClientTurnedAwayException()
        val seam = try {
            WebSocketSeam(
                selfId = selfId,
                remoteId = client.peerId,
                link = client.link,
                dispatcher = dispatcher.limitedParallelism(1),
                roles = RELAY_ROLES,
                connectivity = connectivity,
                settings = linkSettings,
            ).withPrincipal(client.principal)
        } catch (failure: Throwable) {
            client.letGo()
            currentCoroutineContext().ensureActive()
            if (!failure.isTheClients()) throw failure
            log.info { "ws.link.refused path=$path peer=${client.peerId.name()}: $failure" }
            throw ClientTurnedAwayException(failure)
        }
        client.woven.complete(seam)
        return seam
    }

    private fun installWebSocketsIfAbsent(application: Application) {
        installWebSocketsWithPing(application, pingPeriod)
    }

    public companion object {
        /**
         * Default WebSocket ping period. A missed pong within one further ping period tears the
         * session down, so a half-open link is detected in ~2×[DEFAULT_PING_PERIOD] — bounded and
         * symmetric, versus the multi-minute TCP-RTO window a read-only side would otherwise wait.
         */
        public val DEFAULT_PING_PERIOD: Duration = 15.seconds
    }
}

/** One client of a server, which has said its Hello: a [weave] greets that client, and there is no other to weave with. */
internal interface ClientLoom : Loom {
    /** Whoever has this loom is through with it. A client that it did not let in is let go, and its socket closes. */
    fun letGo()
}

/** One client failed in its greeting, or was gone before it, and has been let go. The server is as well as before. */
internal class ClientTurnedAwayException(cause: Throwable? = null) : Exception(cause)

/** For the log. A client picks its own id, and may give none in its URL. */
@OptIn(CoreInternalApi::class)
private fun PeerId?.name(): String = this?.forLog() ?: "(not given)"

/** Whether one client is to blame, so that the next may do better. */
private fun Throwable.isTheClients(): Boolean =
    this is LinkNotOpenedException || this is HelloFormatException || this is HelloSelfConnectionException

/** A client that has said a good Hello, and waits for a weave to answer it. */
private class GreetedClient(val peerId: PeerId, val link: Connection) {
    /** Set before a weave can have this client. */
    @Volatile
    var principal: Principal? = null

    /** Decided once: true when a weave begins to answer, false when the handler has stopped waiting or no weave will. */
    val answering = CompletableDeferred<Boolean>()

    /** What came of the answer: the seam, or `null` if the greeting failed. */
    val woven = CompletableDeferred<Seam?>()

    /** False if the handler has stopped waiting. */
    fun beginAnswer(): Boolean = answering.complete(true)

    /** The handler stops waiting. A weave that has begun goes on. */
    fun withdraw() {
        answering.complete(false)
    }

    /** No weave will have this client, so its handler ends and closes the socket. */
    fun letGo() {
        answering.complete(false)
        woven.complete(null)
    }
}

/** How long a client that is not let in has to answer the Close. An honest one answers in a round trip. */
private val CLOSE_GRACE = 2.seconds

/** This link, with the [first] frame, which has been read already, back in front. */
private fun Connection.after(first: ByteArray): Connection = object : Connection by this {
    override val incoming: Flow<ByteArray> = flow {
        emit(first)
        emitAll(this@after.incoming)
    }
}
