package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** The sockets are real, so neither loom runs on virtual time. Each says so by name, before it opens anything. */
@OptIn(ExperimentalCoroutinesApi::class)
class TestDispatcherRefusalTest {

    @Test
    fun aClientRefusesAStandardTestDispatcher() = runTest { aClientRefuses(StandardTestDispatcher(testScheduler)) }

    @Test
    fun aClientRefusesAnUnconfinedTestDispatcher() = runTest { aClientRefuses(UnconfinedTestDispatcher(testScheduler)) }

    private suspend fun aClientRefuses(dispatcher: CoroutineDispatcher) {
        HttpClient(CIO).use { http ->
            val refusal = assertFailsWith<IllegalStateException> {
                KtorClientLoom(http, dispatcher).join(WebSocketAdvertisement("ws://nowhere.invalid/ws", PeerId("host"), "none"))
            }
            assertContains(refusal.message.orEmpty(), "KtorClientLoom constructed under a TestDispatcher")
        }
    }

    @Test
    fun aServerRefusesATestDispatcher() = testApplication {
        application {
            val refusal = assertFailsWith<IllegalStateException> { KtorServerLoom(this, "/ws", dispatcher = StandardTestDispatcher()) }
            assertContains(refusal.message.orEmpty(), "KtorServerLoom constructed under a TestDispatcher")
        }
        startApplication()
    }
}
