package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import kotlin.test.AfterTest

/**
 * [MeshConformanceSuite] for `NwLoom`s over [SocketNwApi]: everyone finds, dials and accepts everyone, over
 * real sockets. The looms come from [socketNwLoom], as an app's will.
 */
class SocketNwMeshTest : MeshConformanceSuite() {
    private val looms = SocketLooms()

    @AfterTest
    fun nothingIsLeftBehind(): Unit = looms.close()

    override suspend fun newMeshOfSize(n: Int): List<Seam> = coroutineScope {
        val network = InMemoryNetwork()
        val seams = List(n) { looms.loom(network, seed = it).weavingOnARealClock() }
            .map { loom -> async { loom.host(Pattern("mesh")) } }
            .awaitAll()
        seams.forEach { seam -> seam.peers.first { it.size == n } }
        seams
    }
}
