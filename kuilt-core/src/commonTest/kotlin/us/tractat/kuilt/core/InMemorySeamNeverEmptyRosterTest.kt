@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [Seam.peers] always includes `selfId`, and that holds for [InMemoryLoom] across the close of the
 * **last** seam on a mesh too (#4251).
 *
 * `InMemorySeam.peers` is the loom's shared registry viewed through [latchingTo]. `close()` flips the
 * latch and then removes this seam from the registry, so when the last seam closes the registry
 * becomes `{}` an instant after the latch flips. The view reads the two through separate collectors,
 * and a registry reading that reaches the view before the latch reading used to be forwarded: `{}`,
 * which `electHost` refuses with `IllegalArgumentException`. A lobby's eager `host` collector then
 * died, and took the lobby's scope with it.
 *
 * On a multi-threaded dispatcher the two readings race. These tests pin the same interleaving
 * deterministically on the test scheduler.
 */
class InMemorySeamNeverEmptyRosterTest {

    /**
     * A collector still busy with its previous roster when the last seam closes.
     *
     * The collector holds each roster until [gate] lets it go. Releasing it in the same turn as the
     * two closes queues three things in this order: the registry reading (`{}`, conflated over the
     * joiner's departure), the view's own loop, then the latch reading. The view's loop takes the
     * registry reading alone, before the latch reading is in its channel.
     */
    @Test
    fun aSlowCollectorIsNeverHandedAnEmptyRosterWhenTheLastSeamCloses() = runTest {
        val loom = InMemoryLoom()
        val host = loom.host(Pattern("host"))
        val joiner = loom.join(InMemoryTag("join"))

        val seen = mutableListOf<Set<PeerId>>()
        val gate = Channel<Unit>()
        backgroundScope.launch {
            host.peers.collect { roster ->
                seen += roster
                gate.receive()
            }
        }
        runCurrent()
        val beforeClose = seen.toList()

        joiner.close()
        gate.trySend(Unit)
        host.close()
        repeat(4) {
            runCurrent()
            gate.trySend(Unit)
        }
        runCurrent()

        assertAll(
            {
                assertEquals(
                    listOf(setOf(host.selfId, joiner.selfId)),
                    beforeClose,
                    "precondition: the collector must hold the two-peer roster when the closes start",
                )
            },
            {
                assertTrue(
                    seen.none { it.isEmpty() },
                    "Seam.peers always includes selfId, so a collector must never be handed an empty " +
                        "roster, even while the last seam on the mesh closes " +
                        "(got ${seen.map { s -> s.map { it.value } }})",
                )
            },
            {
                assertEquals(
                    setOf(host.selfId),
                    seen.lastOrNull(),
                    "the collector must end on the collapsed roster { selfId } " +
                        "(got ${seen.map { s -> s.map { it.value } }})",
                )
            },
        )
    }

    /**
     * The same interleaving through [StateFlow.value]: the closing thread runs between the reader's
     * check of the latch and its read of the source.
     *
     * The source here flips the latch and then empties itself inside its own `value` read, as
     * `close()` does, so the reader that checked the latch first returns the source's `{}`.
     */
    @Test
    fun valueIsNeverAnEmptyRosterWhenTheLatchFlipsDuringTheRead() {
        val self = PeerId("self")
        val latch = MutableStateFlow(false)
        val registry = MutableStateFlow(setOf(self, PeerId("other")))
        val closesDuringRead = object : StateFlow<Set<PeerId>> by registry {
            override val value: Set<PeerId>
                get() {
                    if (latch.compareAndSet(expect = false, update = true)) registry.value = emptySet()
                    return registry.value
                }
        }
        val view = closesDuringRead.latchingTo(latched = latch, terminal = setOf(self))

        val read = view.value

        assertAll(
            { assertTrue(latch.value, "precondition: the read must have flipped the latch") },
            {
                assertEquals(
                    setOf(self),
                    read,
                    "a read that overlaps the latch must return either the live roster or the terminal " +
                        "one, never what the source holds after the latch (got ${read.map { it.value }})",
                )
            },
        )
    }
}
