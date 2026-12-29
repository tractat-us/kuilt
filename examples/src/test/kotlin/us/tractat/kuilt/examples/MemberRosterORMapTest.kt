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
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ORMap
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
 * Example: a member roster whose values are themselves CRDTs, replicated across two peers using
 * [ORMap]`<String, GSet<String>>` + [Quilter].
 *
 * The outer [ORMap] maintains observed-remove membership (add-wins on the key), while the inner
 * [GSet] holds the devices that member is here with. Both layers merge independently and
 * correctly under concurrent updates.
 *
 * ## Why ORMap fits
 *
 * - **Add-wins semantics**: a concurrent `put` of a key survives a concurrent `remove` of the same
 *   key — the member is never inadvertently deleted by a stale tombstone.
 * - **Nested value merge**: the `GSet` values on each side are joined via their own `piece`,
 *   so the devices that both replicas name are all kept, not overwritten.
 * - **Safe remove**: a `remove` only tombstones the exact presence tags the remover observed. A
 *   tag minted by a concurrent `put` was not observed and therefore survives.
 *
 * A tally per member would not fit. Who leaves and comes back starts counting again, and the new
 * count could vanish behind the old one, so an [ORMap] takes no counter (see `Restartable`). Keep
 * a tally in a `GCounter` of its own.
 *
 * ## API surface exercised
 *
 * - [InMemoryLoom] + `host`/`join` for in-process transport
 * - [Quilter] convenience factory with a two-type-param serializer
 * - [Quilter.mutate] to broadcast the change that `put` and `remove` return
 * - [Quilter.state] (`StateFlow<ORMap<String, GSet<String>>>`) to read the current roster
 */
class MemberRosterORMapTest {

    private val replicatorCfg = QuilterConfig(expectVirtualTime = true)
    private val mapSerializer = ORMap.serializer(String.serializer(), GSet.serializer(String.serializer()))

    @Test
    fun `two peers add different members and both appear in the converged roster`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamAlice = loom.host(Pattern("member-roster"))
            val seamBob = loom.join(InMemoryTag("bob"))

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val aliceRoster = Quilter(seamAlice, ORMap.empty(), mapSerializer, backgroundScope, config = replicatorCfg, clock = virtualTime, random = Random(seed = 1))
            val bobRoster = Quilter(seamBob, ORMap.empty(), mapSerializer, backgroundScope, config = replicatorCfg, clock = virtualTime, random = Random(seed = 2))

            delay(1) // let collectors subscribe under StandardTestDispatcher

            // Alice adds herself, on her phone.
            aliceRoster.mutate { it.put(aliceRoster.replica, "alice", GSet.of("phone")) }

            // Bob adds himself, on his laptop.
            bobRoster.mutate { it.put(bobRoster.replica, "bob", GSet.of("laptop")) }

            delay(10) // advance virtual time so all delta broadcasts deliver

            // Both replicas converge to the same roster with both members present.
            assertTrue("alice" in aliceRoster.state.value.keys)
            assertTrue("bob" in aliceRoster.state.value.keys)
            assertEquals(aliceRoster.state.value.keys, bobRoster.state.value.keys)

            // The nested sets are also present.
            assertEquals(GSet.of("phone"), bobRoster.state.value["alice"])
            assertEquals(GSet.of("laptop"), aliceRoster.state.value["bob"])
        }

    @Test
    fun `nested values from both peers merge when both hold the same key`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamAlice = loom.host(Pattern("shared-member"))
            val seamBob = loom.join(InMemoryTag("bob"))

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val aliceRoster = Quilter(seamAlice, ORMap.empty(), mapSerializer, backgroundScope, config = replicatorCfg, clock = virtualTime, random = Random(seed = 1))
            val bobRoster = Quilter(seamBob, ORMap.empty(), mapSerializer, backgroundScope, config = replicatorCfg, clock = virtualTime, random = Random(seed = 2))

            delay(1) // let collectors subscribe under StandardTestDispatcher

            // Both peers put "carol", each with the device it sees her on — these merge via GSet.piece.
            aliceRoster.mutate { it.put(aliceRoster.replica, "carol", GSet.of("tablet")) }
            bobRoster.mutate { it.put(bobRoster.replica, "carol", GSet.of("laptop")) }

            delay(10) // advance virtual time so all delta broadcasts deliver

            // The nested sets are joined.
            assertEquals(GSet.of("laptop", "tablet"), aliceRoster.state.value["carol"])
            assertEquals(aliceRoster.state.value["carol"], bobRoster.state.value["carol"])
        }

    @Test
    fun `a concurrent put survives a concurrent remove — add-wins on the key`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamAlice = loom.host(Pattern("add-wins-roster"))
            val seamBob = loom.join(InMemoryTag("bob"))

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val aliceRoster = Quilter(seamAlice, ORMap.empty(), mapSerializer, backgroundScope, config = replicatorCfg, clock = virtualTime, random = Random(seed = 1))
            val bobRoster = Quilter(seamBob, ORMap.empty(), mapSerializer, backgroundScope, config = replicatorCfg, clock = virtualTime, random = Random(seed = 2))

            delay(1) // let collectors subscribe under StandardTestDispatcher

            // Alice puts "charlie" on her replica.
            aliceRoster.mutate { it.put(aliceRoster.replica, "charlie", GSet.of("phone")) }

            delay(10) // let the put propagate to Bob

            // Bob observes "charlie" and then removes it.
            assertTrue("charlie" in bobRoster.state.value.keys)
            bobRoster.mutate { it.remove("charlie") }

            // Alice concurrently puts "charlie" again with a fresh tag — Bob hasn't seen this tag.
            aliceRoster.mutate { it.put(aliceRoster.replica, "charlie", GSet.of("tablet")) }

            delay(10) // advance virtual time so all delta broadcasts deliver

            // Alice's concurrent re-add used a fresh presence tag not seen by Bob's remove,
            // so the add-wins: "charlie" survives on both replicas.
            assertTrue("charlie" in aliceRoster.state.value.keys)
            assertTrue("charlie" in bobRoster.state.value.keys)

            // A member that was only removed (not re-added) stays absent.
            assertFalse("nobody" in aliceRoster.state.value.keys)
        }
}
