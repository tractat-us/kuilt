@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.examples

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Example: an add-wins label set replicated across two peers using [ORSet]
 * + [Quilter].
 *
 * Two collaborators manage presence tags on a shared document. Tags can be added
 * and removed, and a concurrent add always wins over a concurrent remove — if one
 * peer removes a tag at the same moment another re-adds it, the add survives the
 * merge. Tags that were removed without a concurrent add disappear cleanly.
 *
 * ## Why ORSet fits
 *
 * - Add-wins semantics match "optimistic collaboration": a re-add should survive
 *   unless the remove definitively happened after it. The causal dot machinery
 *   encodes exactly which prior adds each remove has witnessed.
 * - Unlike [us.tractat.kuilt.crdt.TwoPhaseSet], a removed element can be re-added
 *   freely — there are no permanent tombstones blocking re-entry.
 * - Each peer needs its own [us.tractat.kuilt.crdt.ReplicaId] only for adds;
 *   removes do not mint new identities.
 *
 * ## Serializer note
 *
 * [ORSet] is a parameterised type. Its serializer requires an element serializer:
 * `ORSet.serializer(String.serializer())`. The convenience [Quilter] factory
 * accepts this directly as `valueSerializer`.
 *
 * [ORSet.add] and [ORSet.remove] return a [Patch] — the one element they
 * touched — so a mutation is expressed as
 * `replicator.mutate { s -> s.add(replicator.replica, element) }` and only
 * that element goes on the wire, whatever the set already holds.
 *
 * ## API surface exercised
 *
 * - [InMemoryLoom] + `host`/`join` for in-process transport
 * - [Quilter] convenience factory with a parameterised element serializer
 * - [Quilter.mutate] driving [ORSet.add] / [ORSet.remove], which return a [Patch]
 * - [Quilter.state] (`StateFlow<ORSet<String>>`) to read converged elements
 */
class AddWinsTagSetTest {

    private val replicatorCfg = QuilterConfig(expectVirtualTime = true)

    @Test
    fun `tags added by two peers converge to the union and removed tags disappear`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamAlice = loom.host(Pattern("or-tags"))
            val seamBob = loom.join(InMemoryTag("bob"))

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val aliceTags = Quilter(
                seam = seamAlice,
                initial = ORSet.empty<String>(),
                valueSerializer = ORSet.serializer(String.serializer()),
                scope = backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 1),
            )
            val bobTags = Quilter(
                seam = seamBob,
                initial = ORSet.empty<String>(),
                valueSerializer = ORSet.serializer(String.serializer()),
                scope = backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 2),
            )

            delay(1) // let collectors subscribe under StandardTestDispatcher

            aliceTags.mutate { s -> s.add(aliceTags.replica, "kotlin") }
            aliceTags.mutate { s -> s.add(aliceTags.replica, "networking") }
            bobTags.mutate { s -> s.add(bobTags.replica, "multiplatform") }

            delay(10) // advance virtual time so all delta broadcasts deliver

            // All adds survive; both peers converge to the union.
            assertEquals(
                setOf("kotlin", "networking", "multiplatform"),
                aliceTags.state.value.elements,
            )
            assertEquals(aliceTags.state.value.elements, bobTags.state.value.elements)

            // Bob removes a tag he no longer needs; Alice has no conflicting add.
            bobTags.mutate { s -> s.remove("networking") }

            delay(10) // allow the remove delta to propagate

            assertFalse(aliceTags.state.value.contains("networking"))
            assertFalse(bobTags.state.value.contains("networking"))
        }

    @Test
    fun `concurrent add beats a concurrent remove (add-wins)`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamAlice = loom.host(Pattern("or-tags-add-wins"))
            val seamBob = loom.join(InMemoryTag("bob"))

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val aliceTags = Quilter(
                seam = seamAlice,
                initial = ORSet.empty<String>(),
                valueSerializer = ORSet.serializer(String.serializer()),
                scope = backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 1),
            )
            val bobTags = Quilter(
                seam = seamBob,
                initial = ORSet.empty<String>(),
                valueSerializer = ORSet.serializer(String.serializer()),
                scope = backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 2),
            )

            delay(1) // let collectors subscribe under StandardTestDispatcher

            // Both peers add "featured" so both have it locally before any sync.
            aliceTags.mutate { s -> s.add(aliceTags.replica, "featured") }
            bobTags.mutate { s -> s.add(bobTags.replica, "featured") }

            delay(10) // let the adds propagate — both peers now agree it is present

            assertTrue(aliceTags.state.value.contains("featured"))
            assertTrue(bobTags.state.value.contains("featured"))

            // Alice removes "featured" while Bob concurrently re-adds it.
            // Because Bob's re-add mints a new dot that Alice's remove never witnessed,
            // the add wins and "featured" survives the merge.
            aliceTags.mutate { s -> s.remove("featured") }
            bobTags.mutate { s -> s.add(bobTags.replica, "featured") }

            delay(10) // let the concurrent operations propagate and merge

            // Add-wins: the tag must still be present on both replicas.
            assertTrue(aliceTags.state.value.contains("featured"))
            assertTrue(bobTags.state.value.contains("featured"))
        }
}
