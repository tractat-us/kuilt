/**
 * #4128: a [Quilter] publishes its views and hands frames to its seam with no replicator lock held.
 *
 * On a dispatcher that does not dispatch, a publication resumes its collectors on the publishing
 * thread, and a launched send runs to its first suspension there. Done under the replicator's
 * lock, that runs consumer code under it: a collector that calls back into a node whose own lock is
 * taken before the replicator's can then deadlock against another thread's write, which is the
 * probe's arm 5 on #4128. So each test here asks, at every publication and every send, whether the
 * thread holds any replicator's lock, across every trigger that publishes.
 *
 * Run on `UnconfinedTestDispatcher` here, where the witness is [Quilter.isLockHeldByThisThread].
 * `QuilterPublicationThreadsTest` runs the same rig on an immediate dispatcher on a real thread, with
 * the JVM lock's own `isHeldByCurrentThread` as the witness, which also sees the moment between the
 * last hold counted down and the unlock.
 */
@file:OptIn(QuilterInternalApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.PublicationRig.Published
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuilterPublishesUnlockedTest {

    private fun replicator(seam: Seam, scope: CoroutineScope, seed: Int): Quilter<Rga<String>> = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = Rga.empty(),
        stateSerializer = PublicationRig.MESSAGES.stateSerializer,
        scope = scope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = virtualClock(scope),
        random = Random(seed),
    )

    @Test
    fun everyPublicationOfEveryTriggerResumesItsCollectorsWithNoLockHeld() = runTest(UnconfinedTestDispatcher()) {
        val rig = PublicationRig { it.isLockHeldByThisThread() }
        runScenario(rig)
        val held = rig.sightings.filter { it.held }
        assertAll(
            { assertEquals(emptyList(), held, "collectors resumed with a replicator's lock held") },
            *expectedCells.map { cell ->
                { assertTrue(rig.sightings.any(cell.matches), "the rig never reached ${cell.name}") }
            }.toTypedArray(),
        )
    }

    @Test
    fun noFrameIsHandedToTheSeamWithALockHeld() = runTest(UnconfinedTestDispatcher()) {
        val rig = PublicationRig { it.isLockHeldByThisThread() }
        runScenario(rig)
        val held = rig.sends.filter { it.held }
        assertAll(
            { assertEquals(emptyList(), held, "frames sent with a replicator's lock held") },
            { assertTrue(rig.sends.any { it.kind == "broadcast" }, "the rig never broadcast") },
            { assertTrue(rig.sends.any { it.kind == "sendTo" }, "the rig never sent to one peer") },
        )
    }

    /**
     * a and b link, then a writes through each of its three writers, which b merges as deltas and
     * acks; then c joins and merges both whole states. On `UnconfinedTestDispatcher` b's merge and
     * the ack back to a run on a's write's own stack.
     */
    private suspend fun kotlinx.coroutines.test.TestScope.runScenario(rig: PublicationRig) {
        val loom = InMemoryLoom()
        val a = replicator(rig.seam("a", loom.host(Pattern("publishes-unlocked"))), backgroundScope, 1)
        val b = replicator(rig.seam("b", loom.join(InMemoryTag("b"))), backgroundScope, 2)
        rig.watch("a", a, backgroundScope)
        rig.watch("b", b, backgroundScope)
        testScheduler.runCurrent()

        rig.phase = "apply"
        a.apply(PublicationRig.insert(a, a.state.value, "x"))
        testScheduler.runCurrent()
        rig.phase = "mutate"
        a.mutate { PublicationRig.insert(a, it, "y") }
        testScheduler.runCurrent()
        rig.phase = "mutateOrSkip"
        a.mutateOrSkip { PublicationRig.insert(a, it, "z") }
        testScheduler.runCurrent()

        rig.phase = "join"
        val inboundOpen = CompletableDeferred<Unit>()
        val c = replicator(rig.seam("c", loom.join(InMemoryTag("c")), inboundOpen), backgroundScope, 3)
        rig.watch("c", c, backgroundScope)
        inboundOpen.complete(Unit)
        testScheduler.runCurrent()
        rig.phase = "done"
    }

    /** A cell of the matrix the scenario must reach, so that a green run is not a run that published nothing. */
    private class Cell(val name: String, val matches: (PublicationRig.Sighting) -> Boolean)

    private val expectedCells: List<Cell> = buildList {
        // A local write, through each writer, moves the writer's three state-derived views.
        for (writer in listOf("apply", "mutate", "mutateOrSkip")) {
            for (view in listOf(Published.STATE, Published.DELIVERED, Published.CUT)) {
                add(Cell("a's $view on $writer") { it.replica == "a" && it.view == view && it.phase == writer })
            }
        }
        // A delta merge moves b's, before c exists.
        for (view in listOf(Published.STATE, Published.DELIVERED, Published.CUT)) {
            add(Cell("b's $view on a delta merge") { it.replica == "b" && it.view == view && it.phase != "join" })
        }
        // A whole-state merge moves c's: c joins after every write, so nothing reaches it as a delta.
        for (view in listOf(Published.STATE, Published.DELIVERED, Published.CUT)) {
            add(Cell("c's $view on a whole-state merge") { it.replica == "c" && it.view == view })
        }
        // An ack moves only the watermark.
        add(Cell("a's UNIVERSAL_ACK on an ack") { it.replica == "a" && it.view == Published.UNIVERSAL_ACK })
    }
}
