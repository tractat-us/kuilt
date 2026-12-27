package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, whose buffers fill in real time
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.conformance.DeadLink
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.conformance.StallRig
import us.tractat.kuilt.conformance.StalledMember
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.nw.NwLoom
import kotlin.test.AfterTest
import kotlin.time.Duration.Companion.seconds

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

    /** Over real sockets the looms keep their default stall bound, so this waits for it on the wall clock. */
    override fun stalledMember(): StalledMember =
        StalledMember.IsLetGo(StallRig(patience = NwLoom.DEFAULT_STALL_BOUND + 5.seconds, context = Dispatchers.Default))

    override fun deadLink(): DeadLink =
        DeadLink.CannotStage("a loopback socket that closes tells both ends. `NwMeshConformanceTest` runs it on the same `NwSeam`")
}
