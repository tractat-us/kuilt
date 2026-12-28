package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.websocket.Frame
import io.netty.channel.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets, whose reads block their thread
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.Hello
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * A caller that gives up on a link that is not open yet gets its socket closed. The far end says here whether it was:
 * over a real socket, one that somebody had kept would stay open for as long as the greeting may take, which is 10 s.
 */
class WebSocketAbandonedJoinTest {

    private val accepted = CopyOnWriteArrayList<Channel>()
    private val clients = mutableListOf<HttpClient>()
    private val held = HeldDispatcher()
    private lateinit var serverLoom: KtorServerLoom
    private val server = embeddedServer(
        Netty,
        configure = {
            connector {
                port = 0
                host = LOOPBACK_HOST
            }
            channelPipelineConfig = { accepted += channel() }
        },
    ) { serverLoom = KtorServerLoom(this, PATH, HOST, dispatcher = held) }
    private var port = 0

    @BeforeTest
    fun setUp() {
        server.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
    }

    @AfterTest
    fun tearDown() {
        held.release()
        clients.forEach { it.close() }
        server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
    }

    // ── The caller's own limit, while no app weaves at the server ────────────

    @Test
    fun aJoinThatIsGivenUpClosesItsSocketOnCio() = aJoinThatIsGivenUpClosesItsSocket(CIO)

    @Test
    fun aJoinThatIsGivenUpClosesItsSocketOnOkHttp() = aJoinThatIsGivenUpClosesItsSocket(OkHttp)

    private fun aJoinThatIsGivenUpClosesItsSocket(engine: HttpClientEngineFactory<*>) = runBlocking {
        val seam = withTimeoutOrNull(LIMIT) { KtorClientLoom(client(engine)).join(advertisement()) }
        assertNull(seam, "rig: nobody wove")
        assertTheServerSawItsSocketClose()
    }

    // ── Cancelled while no thread is free, so that the greeting has not begun ─

    @Test
    fun aJoinCancelledBeforeItsGreetingClosesItsSocket() = runBlocking {
        val joining = launch { KtorClientLoom(client(CIO), dispatcher = held).join(advertisement()) }
        held.cancelOnceItIsAsked(joining)
        assertTheServerSawItsSocketClose()
    }

    @Test
    fun aServersWeaveCancelledBeforeItsGreetingClosesTheSocket() = runBlocking {
        val weaving = launch { serverLoom.nextLink() }
        val dialled = client(CIO).webSocketSession("ws://$LOOPBACK_HOST:$port$PATH")
        dialled.send(Frame.Binary(true, Hello.encode(PeerId("friend"))))
        held.cancelOnceItIsAsked(weaving)
        assertNotNull(withTimeoutOrNull(SOON) { dialled.incoming.receiveCatching() }, "the client's socket is still open")
            .let { assertTrue(it.isClosed, "and no Hello was said") }
    }

    /**
     * Two clients are in their greetings at once, and the collector is busy with the first that comes out of it. The
     * other link is open too by then, and nobody but [KtorServerLoom.links] knows of it.
     */
    @Test
    fun aLinkThatItsCollectorWasNeverGivenIsClosed() = runBlocking {
        val given = CompletableDeferred<Seam>()
        val collecting = launch {
            serverLoom.links().collect { seam ->
                given.complete(seam)
                awaitCancellation()
            }
        }
        val http = client(CIO)
        val joins = listOf("one", "two").map { id -> async(Dispatchers.IO) { KtorClientLoom(http, selfPeerId = PeerId(id)).join(advertisement()) } }
        held.onceAsked(times = 2) { held.release() }
        val clients = withTimeout(TEST_WEDGE_BACKSTOP) { joins.awaitAll() }
        val kept = given.await()
        collecting.cancelAndJoin()

        val (taken, forgotten) = clients.partition { it.selfId in kept.peers.value }
        assertEquals(1, forgotten.size, "rig: the collector was given one of the two")
        assertNotNull(withTimeoutOrNull(SOON) { forgotten.single().state.first { it is SeamState.Torn } }, "the link that nobody has is still open")
        assertEquals(setOf(HOST, taken.single().selfId), taken.single().peers.value, "the one it was given is the collector's to close")
        kept.close()
    }

    private fun assertTheServerSawItsSocketClose() {
        assertEquals(1, accepted.size, "rig: it had dialled")
        assertTrue(accepted.single().closeFuture().await(SOON.inWholeMilliseconds, TimeUnit.MILLISECONDS), "the socket is still open")
    }

    private fun client(engine: HttpClientEngineFactory<*>) = HttpClient(engine) { install(ClientWebSockets) }.also { clients += it }

    private fun advertisement() = WebSocketAdvertisement("ws://$LOOPBACK_HOST:$port$PATH", HOST, "nobody-weaves")

    /** Holds what it is given until [release], as a full thread pool does. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val asked = MutableStateFlow(0)
        private val released = CompletableDeferred<Unit>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            released.invokeOnCompletion { Dispatchers.IO.dispatch(context, block) }
            asked.update { it + 1 }
        }

        suspend fun cancelOnceItIsAsked(waiting: Job) = onceAsked(times = 1) {
            waiting.cancel()
            release()
            waiting.join()
        }

        suspend fun onceAsked(times: Int, act: suspend () -> Unit) {
            withTimeout(TEST_WEDGE_BACKSTOP) { asked.first { it >= times } }
            act()
        }

        fun release() {
            released.complete(Unit)
        }
    }

    private companion object {
        const val PATH = "/ws/abandoned"
        val HOST = PeerId("the-host")

        /** Long enough for the dial, which is over loopback. */
        val LIMIT = 1.seconds

        /** Far below the greeting's own 10 s. */
        val SOON = 4.seconds
    }
}
