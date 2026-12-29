@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a [fabricMesh] has beyond a [peerMesh], and what a mesh of a fabric that watches its paths does with them (#4572). */
class FabricMeshTest {
    private val me = PeerId("me")
    private val a = PeerId("a")
    private val b = PeerId("b")
    private val events = mutableListOf<MeshEvent>()
    private val fabric = MutableStateFlow(standing(FabricAvailability.Available))

    // ── what it means that nobody is there ──

    @Test
    fun aSessionThatWaitsIsWeavingWheneverNobodyIsThere(): TestResult = test {
        val mesh = mesh(EmptyRoster.Waits)
        val seen = mutableListOf(mesh.state.value)
        repeat(2) {
            val far = far(mesh)
            seen += mesh.state.value
            far.close()
            runCurrent()
            seen += mesh.state.value
        }
        assertEquals(listOf(SeamState.Weaving, SeamState.Woven, SeamState.Weaving, SeamState.Woven, SeamState.Weaving), seen)
    }

    @Test
    fun aSessionThatWaitsThenEndsIsOverWithItsLastPeer(): TestResult = test {
        val mesh = mesh(EmptyRoster.WaitsThenEnds(CloseReason.Unreachable))
        val seen = mutableListOf(mesh.state.value)
        val far = far(mesh)
        seen += mesh.state.value
        far.close()
        runCurrent()
        seen += mesh.state.value
        assertEquals(listOf(SeamState.Weaving, SeamState.Woven, SeamState.Torn(CloseReason.Unreachable)), seen)
    }

    /** The peer has left on its new link, and its old one has still to be read to its end. */
    @Test
    fun suchASessionIsNotWaitingAgainWhileItReadsWhatItsLastPeerSent(): TestResult = test {
        val mesh = mesh(EmptyRoster.WaitsThenEnds(CloseReason.Unreachable))
        val old = greeted(mesh, nonce = 0xFF)
        val new = greeted(mesh, nonce = 0)
        new.close()
        runCurrent()
        assertEquals(Roster(me) to SeamState.Woven, mesh.peers.value to mesh.state.value)
        old.close()
        runCurrent()
        assertEquals<SeamState>(SeamState.Torn(CloseReason.Unreachable), mesh.state.value)
    }

    // ── what it says of itself ──

    @Test
    fun theCapabilityIsTheFabricsAndTheLinksTogether(): TestResult = test {
        val mesh = mesh()
        val alone = mesh.capability.value
        joinByHand(mesh, a)
        val withALink = mesh.capability.value
        fabric.value = standing(OUT)
        runCurrent()
        val out = mesh.capability.value
        assertAll(
            { assertEquals(fabric.value.roles, alone.roles) },
            { assertEquals(Claim.Yes, alone.watchesPath) },
            { assertEquals(FabricAvailability.Available, alone.availability) },
            { assertEquals<Claim>(Claim.No("there is no link"), alone.confirmsFlush) },
            { assertEquals(alone.copy(encrypted = withALink.encrypted, confirmsFlush = Claim.Yes, features = withALink.features), withALink) },
            { assertEquals(withALink.copy(availability = OUT), out) },
        )
    }

    /** [us.tractat.kuilt.core.Seam.maxPayloadBytes] goes by the links once there are some. Without them there is only what the fabric knows. */
    @Test
    fun theFabricsLargestFrameIsTheBudgetWhileNobodyIsThere(): TestResult = test {
        val silent = testFabricMesh(me, fabric, EmptyRoster.Waits)
        val mesh = testFabricMesh(me, fabric, EmptyRoster.Waits, largestFrame = 1_000)
        val alone = mesh.maxPayloadBytes
        val other = far(mesh)
        val together = mesh.maxPayloadBytes
        other.close()
        runCurrent()

        assertAll(
            { assertNull(silent.maxPayloadBytes) },
            { assertEquals(1_000 - MeshWire.TYPE_BYTES, alone) },
            { assertNotEquals(alone, together, "the link takes more") },
            { assertEquals(alone, mesh.maxPayloadBytes) },
        )
    }

    @Test
    fun aLinkThatOpensDoesNotBringBackWhatTheFabricSaidBefore(): TestResult = test {
        val mesh = mesh()
        runCurrent()
        fabric.value = standing(OUT)
        joinByHand(mesh, a)
        assertEquals(OUT, mesh.capability.value.availability)
    }

    @Test
    fun aSessionThatIsOverFollowsItsFabricNoLonger(): TestResult = test {
        val mesh = mesh()
        runCurrent()
        mesh.close()
        val atTheEnd = mesh.capability.value
        fabric.value = standing(OUT)
        runCurrent()
        assertAll({ assertEquals(atTheEnd, mesh.capability.value) }, { assertEquals(0, fabric.subscriptionCount.value) })
    }

    // ── how its links are doing ──

    @Test
    fun theLinksAreReportedWithWhatWentOverThem(): TestResult = test {
        val mesh = mesh()
        val path = MutableStateFlow<FabricAvailability>(OUT)
        val old = joinByHand(mesh, a, nonce = 0xFF, path = Path.Watched(path))
        val other = greeted(mesh, nonce = 1, id = b)
        repeat(3) { other.send(meshData(byteArrayOf(1))) }
        repeat(2) { mesh.sendTo(a, byteArrayOf(1)) }
        old.reportsStop()
        mesh.broadcast(byteArrayOf(1))
        runCurrent()
        joinByHand(mesh, a, nonce = 0)
        mesh.sendTo(a, byteArrayOf(1))
        val unwatched = FabricAvailability.Unknown(assertIs<Path.No>(other.traits.path).why)
        assertEquals(
            listOf(
                "LinkReport(a, live, framesOut=1, framesIn=0, path=$unwatched)",
                "LinkReport(a, replaced, framesOut=3, framesIn=0, path=$OUT)",
                "LinkReport(b, live, framesOut=1, framesIn=3, path=$unwatched)",
            ),
            mesh.links().map { "$it" }.sorted(),
        )
        mesh.close()
        assertEquals(emptyList(), mesh.links())
    }

    /** The app has still to read what came on the old link, but that one is cut. */
    @Test
    fun aLinkThatIsClosedIsNotReported(): TestResult = test {
        val mesh = testFabricMesh(me, fabric, EmptyRoster.Waits, MeshLimits(drainLimit = 4.seconds), DeliveryPolicy(capacity = 1))
        val old = greeted(mesh, nonce = 0xFF)
        repeat(5) { old.send(meshData(byteArrayOf(1))) }
        greeted(mesh, nonce = 0)
        val before = mesh.links().map { it.isLive }
        advanceTimeBy(9.seconds)
        assertAll(
            { assertEquals(listOf(true, false), before, "rig: the old one is still open") },
            { assertEquals(listOf(true), mesh.links().map { it.isLive }) },
        )
    }

    // ── its limits ──

    @Test
    fun aPathMayBeOutForAsLongAsTheLimitSays(): TestResult = test {
        val mesh = mesh(limits = MeshLimits(pathBound = 4.seconds))
        val path = MutableStateFlow<FabricAvailability>(FabricAvailability.Available)
        joinByHand(mesh, a, path = Path.Watched(path))
        path.value = OUT
        advanceTimeBy(4.seconds)
        val before = mesh.peers.value
        runCurrent()
        assertAll(
            { assertEquals(setOf(me, a), before) },
            { assertEquals(setOf(me), mesh.peers.value) },
            { assertEquals(a, assertIs<MeshEvent.LinkLost>(events.single()).peer) },
        )
    }

    /** Our own frame is still in hand there, so the link would have the whole stall bound. */
    @Test
    fun aReplacedLinkIsKeptForAsLongAsTheLimitSays(): TestResult = test {
        var ended = -1L
        val mesh = testFabricMesh(me, fabric, EmptyRoster.Waits, MeshLimits(drainLimit = 4.seconds)) { if (it is MeshDisplacement.Drained) ended = currentTime }
        val old = joinByHand(mesh, a, nonce = 0xFF)
        old.stop()
        mesh.broadcast(byteArrayOf(1))
        runCurrent()
        greeted(mesh, nonce = 0)
        advanceTimeBy(9.seconds)
        assertEquals(4_000L, ended)
    }

    // ── a peer that takes nothing, and a path that comes and goes: brought over from `:kuilt-nw` (#4402) ──

    /** The time with a working path is what counts, and it adds up. The outages may be all that is wrong, so the peer may be back at once. */
    @Test
    fun aPeerThatTakesNothingOnAFlappingPathIsLetGoAndMayComeBack(): TestResult = test {
        val mesh = mesh()
        val path = takesNothingOnAFlappingPath(mesh)
        advanceTimeBy(STALL / 2 - 1.milliseconds)
        runCurrent()
        val before = mesh.peers.value
        advanceTimeBy(1.milliseconds)
        runCurrent()
        val after = mesh.peers.value
        joinByHand(mesh, a, path = Path.Watched(path))
        assertAll(
            { assertEquals(setOf(me, a), before, "half a bound with a path, an outage, and not quite the other half") },
            { assertEquals(setOf(me), after) },
            { assertEquals(setOf(me, a), mesh.peers.value, "it is back") },
        )
    }

    /** One let-go may be the outage's fault. A second one soon after is not, or the peer would come and go for ever. */
    @Test
    fun aPeerLetGoTwiceOnAFlappingPathIsKeptOut(): TestResult = test {
        val mesh = mesh()
        val refused = List(2) {
            takesNothingOnAFlappingPath(mesh)
            advanceTimeBy(STALL / 2)
            runCurrent()
            assertEquals(setOf(me), mesh.peers.value, "rig: it was let go")
            mesh.refused.value
        }
        assertEquals(listOf(emptySet(), setOf(a)), refused)
    }

    /** It is not to blame for the outage, and has the rest of its time once the path is back. */
    @Test
    fun aPeerWhosePathIsOutIsLeftToThePathBound(): TestResult = test {
        val mesh = mesh(limits = MeshLimits(pathBound = STALL * 6))
        val path = MutableStateFlow<FabricAvailability>(FabricAvailability.Available)
        val far = joinByHand(mesh, a, path = Path.Watched(path))
        far.stop()
        mesh.broadcast(byteArrayOf(7))
        advanceTimeBy(STALL / 2)
        path.value = OUT
        advanceTimeBy(STALL * 3)
        val duringTheOutage = mesh.peers.value
        path.value = FabricAvailability.Available
        advanceTimeBy(STALL / 2 - 1.seconds)
        val justAfter = mesh.peers.value
        far.goOn()
        advanceTimeBy(STALL)
        assertAll(
            { assertEquals(setOf(me, a), duringTheOutage) },
            { assertEquals(setOf(me, a), justAfter, "just after") },
            { assertEquals(setOf(me, a), mesh.peers.value) },
            { assertEquals(listOf(7), far.heard) },
        )
    }

    /** Half a stall bound with a path, half without, and then it is back. */
    private suspend fun TestScope.takesNothingOnAFlappingPath(mesh: Mesh): MutableStateFlow<FabricAvailability> {
        val path = MutableStateFlow<FabricAvailability>(FabricAvailability.Available)
        joinByHand(mesh, a, path = Path.Watched(path)).stop()
        mesh.broadcast(byteArrayOf(1))
        advanceTimeBy(STALL / 2)
        path.value = OUT
        advanceTimeBy(STALL / 2)
        path.value = FabricAvailability.Available
        runCurrent()
        return path
    }

    // ── the rig ──

    private fun standing(availability: FabricAvailability) =
        FabricStanding(setOf(TransportRole.Discovery, TransportRole.Data), availability, watchesPath = Claim.Yes)

    private fun TestScope.mesh(whenEmpty: EmptyRoster = EmptyRoster.Waits, limits: MeshLimits = MeshLimits()): Mesh =
        testFabricMesh(me, fabric, whenEmpty, limits) { events += it }

    /** A mesh of its own, which leaves in good order. */
    private suspend fun TestScope.far(mesh: Mesh): Mesh {
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { mesh.addLink(mine) }
        return testMesh(a, connections = listOf(theirs)).also { runCurrent() }
    }

    /** The far end of a new link, which has said its greeting. */
    private suspend fun TestScope.greeted(mesh: Mesh, nonce: Int, id: PeerId = a): Connection {
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { mesh.addLink(mine) }
        theirs.greetMesh(id, meshNonce(nonce.toByte()))
        runCurrent()
        return theirs
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        val OUT = FabricAvailability.Unavailable("no signal")
        val STALL = DEFAULT_MESH_STALL_BOUND
    }
}
