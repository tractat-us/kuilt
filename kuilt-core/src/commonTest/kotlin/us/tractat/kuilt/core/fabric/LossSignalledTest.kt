package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.withPrincipal
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** The app never reads, so only the transport can say that the link is lost. */
@OptIn(ExperimentalCoroutinesApi::class)
class LossSignalledTest {
    private val gone = IllegalStateException("gone")
    private val news = CompletableDeferred<Unit>()

    @Test
    fun theSeamEndsWithWhatTheTransportSaysAndCutsTheLink() = endsWith({ gone })

    @Test
    fun aSignalThatThrowsIsALossToo() = endsWith({ throw gone })

    @Test
    fun aSeamOfHandshakingHearsItToo() = endsWith({ gone }) { link, far, dispatcher ->
        far.send(Hello.encode(PeerId("bob")))
        handshaking(link, PeerId("ann"), dispatcher)
    }

    /** The other link of the mesh is not touched, and this one is cut and not closed. */
    @Test
    fun aMeshLetsThatPeerGo() = meshLetsGo { it }

    @Test
    fun aMeshHearsItThroughAPrincipal() = meshLetsGo { it.withPrincipal(Principal("alice")) }

    private fun meshLetsGo(wrap: (Connection) -> Connection): TestResult = runTest {
        val me = PeerId("ann")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ends = mutableListOf<String>()
        fun link(peer: PeerId): Connection {
            val (mine, theirs) = connectionPair()
            backgroundScope.launchReadingFarEnd(theirs, peer, meshNonce(), dispatcher)
            return mine
        }
        val links = listOf(wrap(Signalling(link(PeerId("bob")), ends) { gone }), link(PeerId("carol")))
        val mesh = async { hubMesh(LinkMemory(me), links, dispatcher) }.await()
        runCurrent()
        val before = mesh.peers.value
        news.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(setOf(me, PeerId("bob"), PeerId("carol")), before) },
            { assertEquals(setOf(me, PeerId("carol")), mesh.peers.value) },
            { assertEquals("abort", ends.firstOrNull()) },
        )
        mesh.close()
    }

    private fun endsWith(
        why: () -> Throwable,
        weave: suspend (link: Connection, far: Connection, dispatcher: CoroutineContext) -> Seam = { link, _, dispatcher ->
            LinkSeam(FormedLink.ungreeted(link, PeerId("bob")), PeerId("ann"), dispatcher)
        },
    ): TestResult = runTest {
        val (raw, far) = connectionPair()
        val ends = mutableListOf<String>()
        val link = Signalling(raw, ends, why)
        val seam = weave(link, far, UnconfinedTestDispatcher(testScheduler))
        runCurrent()
        val before = seam.state.value
        news.complete(Unit)
        runCurrent()
        val torn = assertIs<SeamState.Torn>(seam.state.value)
        assertAll(
            { assertEquals(SeamState.Woven, before) },
            { assertSame(gone, assertIs<CloseReason.Error>(torn.reason).throwable) },
            { assertEquals(listOf("abort"), ends) },
            { assertEquals(setOf(PeerId("ann")), seam.peers.value) },
        )
    }

    private inner class Signalling(
        raw: Connection,
        private val ends: MutableList<String>,
        private val why: () -> Throwable,
    ) : Connection by raw, LossSignalled {
        override suspend fun awaitLoss(): Throwable {
            news.await()
            return why()
        }

        override suspend fun close() {
            ends += "close"
        }

        override suspend fun abort() {
            ends += "abort"
        }
    }
}
