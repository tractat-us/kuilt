package us.tractat.kuilt.websocket

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: testApplication runs its server on real threads, and the looms' limits are on the same clock
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Hello
import us.tractat.kuilt.core.fabric.HelloAbsentException
import us.tractat.kuilt.core.fabric.HelloSelfConnectionException
import us.tractat.kuilt.core.fabric.HelloUnexpectedPeerException
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Whom a WebSocket session of two lets in, and what becomes of the rest. */
class WebSocketGreetingTest {

    /** The principal extractor's calls: one for each client that got past its Hello. */
    private val attested = CopyOnWriteArrayList<String?>()

    // ── A client that is not one of ours ─────────────────────────────────────

    @Test
    fun aClientThatSendsItsOwnBytesFirstIsRefused() =
        aStrangerIsRefused(CloseReason.Codes.PROTOCOL_ERROR, "not a kuilt Hello") { send(Frame.Binary(true, byteArrayOf(1, 2, 3))) }

    @Test
    fun aClientThatSendsTextIsRefused() =
        aStrangerIsRefused(CloseReason.Codes.PROTOCOL_ERROR, "not a kuilt Hello") { send(Frame.Text("hello")) }

    @Test
    fun aClientThatSendsAnEmptyMessageIsRefused() =
        aStrangerIsRefused(CloseReason.Codes.PROTOCOL_ERROR, "not a kuilt Hello") { send(Frame.Binary(true, ByteArray(0))) }

    @Test
    fun aClientThatNamesAnotherPeerThanItsAddressDoesIsRefused() =
        aStrangerIsRefused(CloseReason.Codes.VIOLATED_POLICY, "the Hello names another peer than ?peer=") {
            send(Frame.Binary(true, Hello.encode(PeerId("somebody-else"))))
        }

    @Test
    fun aClientThatSaysNothingIsRefusedWhenItsTimeIsUp() =
        aStrangerIsRefused(CloseReason.Codes.VIOLATED_POLICY, "no Hello within 300ms", SOON) { }

    /** The weave is waiting before the stranger comes, so it is the stranger's to hold up. */
    private fun aStrangerIsRefused(
        code: CloseReason.Codes,
        why: String,
        bound: Duration = LONG,
        says: suspend DefaultWebSocketSession.() -> Unit,
    ) = greetingTest(bound) { server ->
        val woven = async { server.nextLink() }
        val stranger = dial("stranger")
        stranger.says()
        val reason = stranger.closeReason.await()

        val client = clientLoom("friend").join(advertisement())
        assertAll(
            { assertEquals(code, reason?.knownReason, "the close code") },
            { assertEquals(why, reason?.message, "the close reason") },
            { assertEquals(listOf<String?>("friend"), attested.toList(), "nobody looks into who the stranger is") },
        )
        assertEquals(setOf(HOST, PeerId("friend")), woven.await().peers.value, "the weave has the next client")
        client.close()
    }

    /** The stranger still has most of its 10 s when the next client comes. */
    @Test
    fun aClientThatSaysNothingDoesNotHoldUpTheNext() = greetingTest(LONG) { server ->
        val woven = async { server.nextLink() }
        val silent = dial("silent")

        val client = clientLoom("friend").join(advertisement())
        assertEquals(setOf(HOST, PeerId("friend")), woven.await().peers.value)
        assertFalse(silent.closeReason.isCompleted, "rig: the silent client is still being waited for")
        client.close()
    }

    /**
     * It says the Hello of a peer that paces its links, and the link needs one more word from it. That holds the weave
     * that took it, but for no longer than a greeting may take.
     */
    @Test
    fun aClientThatGreetsAndGoesSilentHoldsItsWeaveForOneGreeting() = greetingTest(SOON) { server ->
        val woven = async { server.nextLink() }
        val silent = dial("silent")
        silent.send(Frame.Binary(true, Hello.encode(PeerId("silent")).also { it[FLAGS_LOW_BYTE] = PACED }))
        assertNotNull(silent.incoming.receiveCatching().getOrNull(), "rig: the weave answered it")
        silent.closeReason.await()

        val client = clientLoom("friend").join(advertisement())
        assertEquals(setOf(HOST, PeerId("friend")), woven.await().peers.value)
        client.close()
    }

    // ── Who the two ends are ─────────────────────────────────────────────────

    @Test
    fun aClientWithNoIdInItsAddressIsWhomItsHelloSays() = greetingTest(LONG) { server ->
        val woven = async { server.nextLink() }
        dial(peer = null).send(Frame.Binary(true, Hello.encode(PeerId("only-in-the-hello"))))
        assertEquals(setOf(HOST, PeerId("only-in-the-hello")), woven.await().peers.value)
    }

    @Test
    fun aClientRefusesAServerThatIsNotTheOneAdvertised() = greetingTest(LONG) { server ->
        val woven = async { server.nextLink() }
        val refused = assertFailsWith<HelloUnexpectedPeerException> {
            clientLoom("misled").join(advertisement(PeerId("another-host")))
        }
        val client = clientLoom("friend").join(advertisement())
        assertAll(
            { assertEquals(PeerId("another-host"), refused.expected) },
            { assertEquals(HOST, refused.received) },
        )
        assertEquals(setOf(HOST, PeerId("friend")), woven.await().peers.value, "the weave outlives the client that left")
        client.close()
    }

    /** One id at both ends, which each end refuses for itself. The weave takes the next client. */
    @Test
    fun aPeerDoesNotLinkToItself() = greetingTest(LONG) { server ->
        val woven = async { server.nextLink() }
        assertFailsWith<HelloSelfConnectionException> { clientLoom(HOST.value).join(advertisement()) }

        val client = clientLoom("friend").join(advertisement())
        assertEquals(setOf(HOST, PeerId("friend")), woven.await().peers.value)
        client.close()
    }

    // ── A server whose app is not weaving ────────────────────────────────────

    @Test
    fun aClientThatNobodyTakesIsToldToComeBack() = greetingTest(SOON) { server ->
        val early = dial("early")
        early.send(Frame.Binary(true, Hello.encode(PeerId("early"))))
        val reason = early.closeReason.await()

        val woven = async { server.nextLink() }
        val client = clientLoom("friend").join(advertisement())
        assertAll(
            { assertEquals(CloseReason.Codes.TRY_AGAIN_LATER, reason?.knownReason) },
            { assertEquals("nobody took the link within 300ms", reason?.message) },
        )
        assertEquals(setOf(HOST, PeerId("friend")), woven.await().peers.value, "a weave that comes later never hears of it")
        client.close()
    }

    @Test
    fun joinGivesUpOnAServerThatDoesNotWeave() = greetingTest(LONG) {
        assertFailsWith<HelloAbsentException> { clientLoom("early", SOON).join(advertisement()) }
    }

    /** The caller's own limit is shorter than the greeting's, and no weave is there. */
    @Test
    fun aClientThatGivesUpFirstLeavesNoGhost() = greetingTest(LONG) { server ->
        assertNull(withTimeoutOrNull(SOON) { clientLoom("gave-up").join(advertisement()) }, "rig: nobody wove")
        assertEquals(listOf<String?>("gave-up"), attested.toList(), "rig: it had said its Hello")

        val woven = async { server.nextLink() }
        val client = clientLoom("friend").join(advertisement())
        assertEquals(setOf(HOST, PeerId("friend")), woven.await().peers.value)
        client.close()
    }

    // ── Frames that come early ───────────────────────────────────────────────

    /**
     * A client that offers nothing may send as soon as it has said its Hello, before the server has answered. So some
     * of these wait for the weave behind the Hello, and the rest come while it opens the link.
     */
    @Test
    fun framesSentRightBehindTheHelloAllArriveOnceInOrder() = greetingTest(LONG) { server ->
        val eager = dial("eager")
        eager.send(Frame.Binary(true, Hello.encode(PeerId("eager"))))
        repeat(EARLY / 2) { eager.send(Frame.Binary(true, "$it".encodeToByteArray())) }
        val woven = async { server.nextLink() }
        (EARLY / 2 until EARLY).forEach { eager.send(Frame.Binary(true, "$it".encodeToByteArray())) }

        assertEquals((0 until EARLY).map { "$it" }, woven.await().payloads(EARLY))
    }

    /** Neither end waits for the other to be ready. */
    @Test
    fun framesSentAsSoonAsEachEndHasItsSeamAllArriveOnceInOrder() = greetingTest(LONG) { server ->
        val sent = (0 until EARLY).map { "$it" }
        val fromTheClient = async {
            server.nextLink().also { host -> sent.forEach { host.broadcast(it.encodeToByteArray()) } }.payloads(EARLY)
        }
        val client = clientLoom("friend").join(advertisement())
        sent.forEach { client.broadcast(it.encodeToByteArray()) }
        val fromTheHost = client.payloads(EARLY)
        val atTheHost = fromTheClient.await()
        assertAll(
            { assertEquals(sent, fromTheHost, "the client's app") },
            { assertEquals(sent, atTheHost, "the host's app") },
        )
        client.close()
    }

    // ── Rig ──────────────────────────────────────────────────────────────────

    private interface Rig : CoroutineScope {
        suspend fun dial(peer: String?): DefaultWebSocketSession
        fun clientLoom(id: String, greetingBound: Duration = LONG): KtorClientLoom
        fun advertisement(serverPeerId: PeerId = HOST): WebSocketAdvertisement
    }

    private fun greetingTest(greetingBound: Duration, body: suspend Rig.(KtorServerLoom) -> Unit) = testApplication {
        val server = serverLoom(application, greetingBound)
        startApplication()
        withTimeout(TEST_WEDGE_BACKSTOP) {
            coroutineScope { rig(this).body(server) }
        }
    }

    private fun ApplicationTestBuilder.rig(scope: CoroutineScope): Rig {
        val http = createClient { install(WebSockets) }
        return object : Rig, CoroutineScope by scope {
            override suspend fun dial(peer: String?) = http.webSocketSession(PATH + peer?.let { "?peer=$it" }.orEmpty())

            override fun clientLoom(id: String, greetingBound: Duration) = KtorClientLoom(
                httpClient = http,
                dispatcher = Dispatchers.Default,
                selfPeerId = PeerId(id),
                weft = { WebSocketDialContext() },
                connectivity = UnobservedConnectivity,
                policy = DeliveryPolicy.Reliable,
                derivedIds = DerivedIdScope.PerRoom,
                linkSettings = LinkSettings(greetingBound),
            )

            override fun advertisement(serverPeerId: PeerId) =
                WebSocketAdvertisement(url = "ws://localhost$PATH", serverPeerId = serverPeerId, sessionName = "greeting")
        }
    }

    private fun serverLoom(application: Application, greetingBound: Duration) = KtorServerLoom(
        application = application,
        path = PATH,
        selfPeerId = HOST,
        dispatcher = Dispatchers.IO,
        pingPeriod = KtorServerLoom.DEFAULT_PING_PERIOD,
        principalExtractor = { call -> call.request.queryParameters["peer"].let { attested += it; it?.let(::Principal) } },
        connectivity = UnobservedConnectivity,
        linkSettings = LinkSettings(greetingBound),
    )

    private suspend fun Seam.payloads(count: Int): List<String> =
        incoming.take(count).toList().map { it.toByteArray().decodeToString() }

    private companion object {
        const val PATH = "/ws/greeting"
        val HOST = PeerId("the-host")
        const val EARLY = 400

        /** A limit that a test waits out. */
        val SOON = 300.milliseconds

        /** The fabric's own limit, which no test here comes near. */
        val LONG = 10.seconds

        /** The `Hello`'s two bytes of flags come after its magic and its version, and pacing is the lowest bit. */
        const val FLAGS_LOW_BYTE = 6
        const val PACED: Byte = 1
    }
}
