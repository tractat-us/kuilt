package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.server.application.Application
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.websocket.Frame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets, and the looms' limits are on the same clock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.Hello
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** A client that has said its Hello waits for its own greeting, and never for another client's. */
class ManyClientsAtOnceTest {

    private val http = HttpClient(CIO) {
        install(ClientWebSockets)
        engine {
            maxConnectionsCount = 2 * CROWD
            endpoint { maxConnectionsPerRoute = 2 * CROWD }
        }
    }
    private var server: EmbeddedServer<*, *>? = null

    @AfterTest
    fun tearDown() {
        http.close()
        server?.stop(gracePeriodMillis = 0, timeoutMillis = 500)
    }

    /** One greeting at a time would take [CROWD] round trips, which is far more than the 10 s a client waits. */
    @Test
    fun aRoomHostLetsACrowdInOverASlowNetwork() = aCrowdGetsInOverASlowNetwork { roomHost(it) }

    @Test
    fun aRoomHostLetsAFriendInBesideClientsThatHaveGoneSilent() = aFriendGetsInBesideSilentClients { roomHost(it) }

    /** The host took this client and then could not make its room. The client must not wait out its 10 s for that. */
    @Test
    fun aClientWhoseRoomCannotBeMadeIsLetGo() = hosting({ roomHost(it, actAs = { error("no persona today") }).orFail("no persona today") }) { port ->
        val client = http.webSocketSession("ws://127.0.0.1:$port$PATH")
        client.send(Frame.Binary(true, Hello.encode(PeerId("let-go"))))
        val heard = assertNotNull(withTimeoutOrNull(FAR_BELOW_A_GREETING) { client.incoming.receiveCatching() }, "its socket is still open")
        assertTrue(heard.isClosed, "and nobody greeted it")
    }

    private fun (suspend () -> Unit).orFail(why: String): suspend () -> Unit = {
        assertEquals(why, assertFailsWith<IllegalStateException> { this() }.message)
    }

    @Test
    fun linksLetsACrowdInOverASlowNetwork() = aCrowdGetsInOverASlowNetwork { links(it) }

    @Test
    fun linksLetsAFriendInBesideClientsThatHaveGoneSilent() = aFriendGetsInBesideSilentClients { links(it) }

    private fun aCrowdGetsInOverASlowNetwork(host: (Application) -> (suspend () -> Unit)) = hosting(host) { port ->
        DelayingProxy(port, ROUND_TRIP / 2).use { slow ->
            val failures = List(CROWD) { i ->
                async { runCatchingCancellable { clientLoom("client-$i").join(advertisement(slow.port)) }.exceptionOrNull() }
            }.awaitAll().filterNotNull()
            assertEquals(emptyList(), failures.map { it.toString() }, "${failures.size} of $CROWD clients did not get in")
        }
    }

    private fun aFriendGetsInBesideSilentClients(host: (Application) -> (suspend () -> Unit)) = hosting(host) { port ->
        // Each has the Hello of a peer that paces its links, which the server answers. The link needs one more word from it.
        repeat(SILENT) { i ->
            val silent = http.webSocketSession("ws://127.0.0.1:$port$PATH")
            silent.send(Frame.Binary(true, Hello.encode(PeerId("silent-$i")).also { it[FLAGS_LOW_BYTE] = PACED }))
            if (i == 0) assertNotNull(silent.incoming.receiveCatching().getOrNull(), "rig: the server answered it")
        }
        assertNotNull(
            withTimeoutOrNull(FAR_BELOW_A_GREETING) { clientLoom("friend").join(advertisement(port)) },
            "the friend waits for the clients before it",
        )
    }

    // ── Rig ──────────────────────────────────────────────────────────────────

    private fun roomHost(application: Application, actAs: suspend () -> ActAs = { ActAs.Device }): suspend () -> Unit {
        val host = KtorRoomHost(
            application, PATH, HOST, Pattern("crowd"), InMemoryDeviceKeyStore(),
            actAs = actAs,
            admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(CROWD)),
        )
        return { host.start { awaitCancellation() } }
    }

    private fun links(application: Application): suspend () -> Unit {
        val loom = KtorServerLoom(application, PATH, HOST)
        return {
            coroutineScope {
                loom.links().collect { seam ->
                    launch { seam.incoming.collect { } }
                }
            }
        }
    }

    private fun hosting(mount: (Application) -> (suspend () -> Unit), body: suspend CoroutineScope.(port: Int) -> Unit) {
        lateinit var accept: suspend () -> Unit
        // Out here: inside `runBlocking` the server would be its child, and it would wait for the server to stop.
        val started = embeddedServer(Netty, port = 0, host = "127.0.0.1") { accept = mount(this) }.also { server = it }
        started.start(wait = false)
        runBlocking(Dispatchers.Default) {
            withTimeout(TEST_WEDGE_BACKSTOP) {
                val accepting = launch { accept() }
                body(started.engine.resolvedConnectors().first().port)
                accepting.cancel()
            }
        }
    }

    private fun clientLoom(id: String) = KtorClientLoom(http, selfPeerId = PeerId(id))

    private fun advertisement(port: Int) = WebSocketAdvertisement("ws://127.0.0.1:$port$PATH", HOST, "crowd")

    private companion object {
        const val PATH = "/ws/crowd"
        val HOST = PeerId("the-host")
        const val CROWD = 60
        val ROUND_TRIP = 400.milliseconds
        const val SILENT = 4

        /** Long enough for a dial and a greeting over loopback, and far below the 10 s that a silent client is given. */
        val FAR_BELOW_A_GREETING = 5.seconds

        /** The `Hello`'s two bytes of flags come after its magic and its version, and pacing is the lowest bit. */
        const val FLAGS_LOW_BYTE = 6
        const val PACED: Byte = 1
    }
}
