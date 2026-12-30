package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.application.Application
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets, and the looms' limits are on the same clock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.fabric.Hello
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * What a client can hold at a server that does not let it in: no socket, no handler and little memory. Each client here is
 * a [RawClient], which answers no Close. A client library answers it, and so it cannot show whether the server waits for that.
 */
class WebSocketHangUpTest {

    private val http = HttpClient(CIO) { install(ClientWebSockets) }
    private var server: EmbeddedServer<*, *>? = null

    @AfterTest
    fun tearDown() {
        http.close()
        server?.stop(gracePeriodMillis = 0, timeoutMillis = 500)
    }

    // ── A client that does not answer the Close ──────────────────────────────

    @Test
    fun aClientThatSaysNothingIsCutOff() = isCutOff(CloseReason.Codes.VIOLATED_POLICY) { }

    @Test
    fun aClientThatIsNoKuiltIsCutOff() = isCutOff(CloseReason.Codes.PROTOCOL_ERROR) { it.binary(byteArrayOf(1, 2, 3)) }

    @Test
    fun aClientThatNobodyTakesIsCutOff() = isCutOff(CloseReason.Codes.TRY_AGAIN_LATER) { it.binary(Hello.encode(STRANGER)) }

    private fun isCutOff(code: CloseReason.Codes, says: (RawClient) -> Unit) = serving({ loom(it) }) { _, port ->
        RawClient(port, PATH).use { stranger ->
            says(stranger)
            assertEquals(RawClient.End(code.code.toInt(), socketEnded = true), stranger.endWithin(LIMIT + AMPLE))
        }
    }

    /** The answers to its pings fill the socket, so the Close cannot be written either. */
    @Test
    fun aClientThatReadsNothingIsCutOff() = serving({ loom(it) }) { _, port ->
        RawClient(port, PATH).use { stranger ->
            val cutOff = CompletableDeferred<Unit>()
            thread(isDaemon = true, name = "pings") { stranger.pingUntilCutOff(); cutOff.complete(Unit) }
            assertNotNull(withTimeoutOrNull(LIMIT + AMPLE) { cutOff.await() }, "its socket is still open")
        }
    }

    @Test
    fun aClientWhoseRoomCannotBeMadeIsCutOff() = serving({ loom(it) }) { loom, port ->
        val host = async { runCatchingCancellable { roomHost(loom) { error("no persona today") }.start { } } }
        RawClient(port, PATH).use { stranger ->
            stranger.binary(Hello.encode(STRANGER))
            assertEquals(RawClient.End(CloseReason.Codes.NORMAL.code.toInt(), socketEnded = true), stranger.endWithin(LIMIT + AMPLE))
        }
        assertEquals("no persona today", host.await().exceptionOrNull()?.message)
    }

    // ── A server that took a client and does not get round to answering it ───

    /** The host goes on: its late answer for the client that was turned away is no failure of its own, and makes no room. */
    @Test
    fun aClientIsNotKeptWaitingForWhomTheRoomSpeaksAs() = serving({ loom(it) }) { loom, port ->
        val slow = CompletableDeferred<Unit>()
        val asked = AtomicInteger()
        val rooms = CopyOnWriteArrayList<Set<PeerId>>()
        val friendIsIn = CompletableDeferred<Unit>()
        val host = launch {
            roomHost(loom) {
                if (asked.getAndIncrement() == 0) slow.await()
                ActAs.Device
            }.start { room ->
                rooms += setOf(room.selfId)
                friendIsIn.complete(Unit)
                awaitCancellation()
            }
        }
        RawClient(port, PATH).use { stranger ->
            stranger.binary(Hello.encode(STRANGER))
            assertEquals(RawClient.End(CloseReason.Codes.TRY_AGAIN_LATER.code.toInt(), socketEnded = true), stranger.endWithin(LIMIT + AMPLE))
            assertEquals(1, asked.get(), "rig: the host had taken it")
        }
        slow.complete(Unit)

        val friend = clientLoom("friend").join(advertisement(port))
        friendIsIn.await()
        assertEquals(1, rooms.size, "a room for each client that got in")
        assertTrue(host.isActive, "the host still serves")
        friend.close()
        host.cancel()
    }

    @Test
    fun aClientThatLeavesWhileItsRoomIsMadeIsNotWaitedFor() = ServerLog().use { log ->
        serving({ loom(it, LONG) }) { loom, port ->
            val asked = CompletableDeferred<Unit>()
            val host = launch {
                roomHost(loom) {
                    asked.complete(Unit)
                    awaitCancellation()
                }.start { }
            }
            RawClient(port, PATH).use { it.binary(Hello.encode(PeerId("left-the-host"))); asked.await() }
            log.assertSays("ws.link.left path=$PATH peer=left-the-host: it waited for a weave")
            host.cancel()
        }
    }

    @Test
    fun aClientIsNotKeptWaitingForItsPrincipal() = serving({ loom(it) { awaitCancellation() } }) { _, port ->
        RawClient(port, PATH).use { stranger ->
            stranger.binary(Hello.encode(STRANGER))
            assertEquals(RawClient.End(CloseReason.Codes.TRY_AGAIN_LATER.code.toInt(), socketEnded = true), stranger.endWithin(LIMIT + AMPLE))
        }
    }

    @Test
    fun aClientThatLeavesWhileItsPrincipalIsSoughtIsNotWaitedFor() = ServerLog().use { log ->
        val asked = CompletableDeferred<Unit>()
        serving({ loom(it, LONG) { asked.complete(Unit); awaitCancellation() } }) { _, port ->
            RawClient(port, PATH).use { it.binary(Hello.encode(PeerId("left-the-check"))); asked.await() }
            log.assertSays("ws.link.left path=$PATH peer=left-the-check: it waited for a weave")
        }
    }

    // ── How much a client can have the server read ───────────────────────────

    /** The server would hold a buffer of the length that the header names, for as long as the client keeps it waiting. */
    @Test
    fun aFrameTooLargeForAHelloIsRefusedByItsHeader() = serving({ loom(it, LONG) }) { _, port ->
        RawClient(port, PATH).use { stranger ->
            withContext(Dispatchers.IO) { stranger.awaitPong() }
            stranger.onlyTheHeaderOf(LARGE.toLong())
            assertEquals(RawClient.End(CloseReason.Codes.TOO_BIG.code.toInt(), socketEnded = true), stranger.endWithin(FAR_BELOW_LONG))
        }
    }

    // ── A session that Ktor ends by itself ───────────────────────────────────

    /** Ktor waits for no answer to a Close of its own, so the handler is over at once and could take the socket with it. */
    @Test
    fun aClientLearnsThatItsFrameWasTooLarge() = hearsWhyThoughTheHandlerIsAhead(CloseReason.Codes.TOO_BIG) { it.onlyTheHeaderOf(LARGE.toLong()) }

    @Test
    fun aClientLearnsThatItBrokeTheProtocol() = hearsWhyThoughTheHandlerIsAhead(CloseReason.Codes.PROTOCOL_ERROR) { it.ofNoKnownType() }

    private fun hearsWhyThoughTheHandlerIsAhead(code: CloseReason.Codes, says: (RawClient) -> Unit) = HandlerAheadOfTheClose().use { order ->
        serving({ loom(it, LONG) }, order::install) { _, port ->
            RawClient(port, PATH).use { stranger ->
                withContext(Dispatchers.IO) { stranger.awaitPong() }
                says(stranger)
                val end = stranger.endWithin(FAR_BELOW_LONG)
                assertEquals(1, order.timesHeld, "rig: the handler was held on the socket's loop")
                assertEquals(RawClient.End(code.code.toInt(), socketEnded = true), end)
            }
        }
    }

    /** The limit is the Hello's own, and it is over with the Hello. */
    @Test
    fun theLargestHelloIsReadAndSoIsALargeFrameAfterIt() = serving({ loom(it, LONG) }) { loom, port ->
        val woven = async { loom.nextLink() }
        val id = PeerId("i".repeat(LONGEST_ID))
        RawClient(port, PATH).use { client ->
            client.binary(Hello.encode(id))
            val answer = withContext(Dispatchers.IO) { client.nextFrame() }
            assertEquals(HOST, Hello.decode(answer))
            client.binary(ByteArray(LARGE))
            assertEquals(LARGE, woven.await().incoming.first().toByteArray().size)
        }
    }

    // ── Rig ──────────────────────────────────────────────────────────────────

    private suspend fun RawClient.endWithin(atMost: Duration) = withContext(Dispatchers.IO) { end(atMost) }

    private suspend fun ServerLog.assertSays(line: String) =
        assertNotNull(withTimeoutOrNull(FAR_BELOW_LONG) { lines.first { line in it } }, "the handler still waits: ${lines.value}")

    private fun loom(
        application: Application,
        greetingBound: Duration = LIMIT,
        principal: suspend () -> Principal? = { null },
    ) = KtorServerLoom(
        application = application,
        path = PATH,
        selfPeerId = HOST,
        dispatcher = Dispatchers.IO,
        pingPeriod = KtorServerLoom.DEFAULT_PING_PERIOD,
        principalExtractor = { principal() },
        connectivity = UnobservedConnectivity,
        linkSettings = LinkSettings(greetingBound),
    )

    private fun roomHost(loom: KtorServerLoom, actAs: suspend () -> ActAs) = KtorRoomHost(
        path = PATH,
        serverPeerId = HOST,
        pattern = Pattern("hang-up"),
        loom = loom,
        nextClient = loom::nextClient,
        deviceKeyStore = InMemoryDeviceKeyStore(),
        actAs = actAs,
        admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(4)),
    )

    private fun serving(
        mount: (Application) -> KtorServerLoom,
        engine: NettyApplicationEngine.Configuration.() -> Unit = {},
        body: suspend CoroutineScope.(loom: KtorServerLoom, port: Int) -> Unit,
    ) {
        lateinit var loom: KtorServerLoom
        // Out here: inside `runBlocking` the server would be its child, and it would wait for the server to stop.
        val started = embeddedServer(
            Netty,
            configure = {
                connector { port = 0; host = LOOPBACK_HOST }
                engine()
            },
        ) { loom = mount(this) }.also { server = it }
        started.start(wait = false)
        runBlocking(Dispatchers.Default) {
            withTimeout(TEST_WEDGE_BACKSTOP) { body(loom, started.engine.resolvedConnectors().first().port) }
        }
    }

    private fun clientLoom(id: String) = KtorClientLoom(http, selfPeerId = PeerId(id))

    private fun advertisement(port: Int) = WebSocketAdvertisement("ws://$LOOPBACK_HOST:$port$PATH", HOST, "hang-up")

    private companion object {
        const val PATH = "/ws/hang-up"
        val HOST = PeerId("the-host")
        val STRANGER = PeerId("stranger")

        /** A limit that a test waits out. */
        val LIMIT = 2.seconds

        /** For the server to close the socket once the limit has passed, on a busy machine too. */
        val AMPLE = 8.seconds

        /** The fabric's own limit, which no test here comes near. */
        val LONG = 10.seconds

        /** What need not wait for [LONG] is over by then, on a busy machine too. */
        val FAR_BELOW_LONG = 5.seconds

        /** Far more than any Hello, and little enough for a test to send. */
        const val LARGE = 1_000_000

        /** A Hello's id is at most this many bytes. */
        const val LONGEST_ID = 65_535
    }
}
