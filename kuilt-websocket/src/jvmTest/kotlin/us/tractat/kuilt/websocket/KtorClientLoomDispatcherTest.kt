package us.tractat.kuilt.websocket

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the loom refuses a test's, since its socket is real
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** kuilt keeps time on Apple only for a link on `Dispatchers.Default` itself, and not for a view of it (#4978). */
class KtorClientLoomDispatcherTest {
    @Test
    fun aSessionRunsOnTheDispatcherItselfAndNotOnAViewOfIt() = testApplication {
        val views = mutableListOf<Int>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Dispatchers.Default.dispatch(context, block)

            override fun limitedParallelism(parallelism: Int, name: String?): CoroutineDispatcher {
                views += parallelism
                return Dispatchers.Default.limitedParallelism(parallelism, name)
            }
        }
        val serverLoom = KtorServerLoom(application, "/ws/dispatcher")
        val clientLoom = KtorClientLoom(createClient { install(WebSockets) }, dispatcher)
        val advertisement = WebSocketAdvertisement("ws://localhost/ws/dispatcher", serverLoom.selfPeerId, "client")

        val (server, client) = connectPair(serverLoom, advertisement, clientLoom)
        client.close()
        server.close()

        assertEquals(emptyList(), views)
    }
}
