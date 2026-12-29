@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.examples

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Example: collaborative JSON document sync using [JsonCrdt] + [Quilter].
 *
 * Two peers edit different fields of a shared document concurrently. Each peer
 * mutates its own replica locally; [Quilter] broadcasts the deltas and
 * both documents converge to a merged result that includes all edits.
 *
 * ## Why JsonCrdt fits
 *
 * - Concurrent edits to different keys always merge cleanly — no field can silently
 *   overwrite another.
 * - Nested objects merge recursively: Alice can add a "bio" key inside "profile"
 *   while Bob adds "location" inside the same object, and both keys survive.
 * - Two values written to one place at once are both kept, so the application can show the
 *   conflict and settle it with one more write, rather than having one write win silently.
 *
 * ## API surface exercised
 *
 * - [InMemoryLoom] + `host`/`join` for in-process transport
 * - [Quilter] convenience factory with [JsonCrdt.serializer]
 * - [Quilter.mutate] with [JsonCrdt.set] for field edits
 * - [JsonPath] to name a field inside an object, so that only that field travels
 */
class CollabDocTest {

    private val replicatorCfg = QuilterConfig(expectVirtualTime = true)

    @Test
    fun `two peers editing different top-level fields converge`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamAlice = loom.host(Pattern("collab-doc"))
            val seamBob = loom.join(InMemoryTag("bob"))

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val aliceDoc = Quilter(
                seamAlice,
                JsonCrdt.empty(),
                JsonCrdt.serializer(),
                backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 1),
            )
            val bobDoc = Quilter(
                seamBob,
                JsonCrdt.empty(),
                JsonCrdt.serializer(),
                backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 2),
            )

            delay(1) // let collectors subscribe under StandardTestDispatcher

            // Alice sets the document title.
            aliceDoc.mutate { it.edit(aliceDoc.replica) { set(JsonPath("title"), JsonContent.Value("Quarterly Report")) } }

            // Bob concurrently sets the author field.
            bobDoc.mutate { it.edit(bobDoc.replica) { set(JsonPath("author"), JsonContent.Value("Bob")) } }

            delay(10) // advance virtual time so all delta broadcasts deliver

            // Both peers must see both fields.
            assertEquals(setOf("title", "author"), aliceDoc.state.value.keys)
            assertEquals(aliceDoc.state.value.keys, bobDoc.state.value.keys)
        }

    @Test
    fun `concurrent edits to different nested fields both survive`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamAlice = loom.host(Pattern("nested-doc"))
            val seamBob = loom.join(InMemoryTag("bob"))

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val aliceDoc = Quilter(
                seamAlice,
                JsonCrdt.empty(),
                JsonCrdt.serializer(),
                backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 1),
            )
            val bobDoc = Quilter(
                seamBob,
                JsonCrdt.empty(),
                JsonCrdt.serializer(),
                backgroundScope,
                config = replicatorCfg,
                clock = virtualTime,
                random = Random(seed = 2),
            )

            delay(1) // let collectors subscribe under StandardTestDispatcher

            // Alice and Bob each populate a different nested key in "profile".
            val profile = JsonPath("profile")
            aliceDoc.mutate { it.edit(aliceDoc.replica) { set(profile / "name", JsonContent.Value("Alice")) } }
            bobDoc.mutate { it.edit(bobDoc.replica) { set(profile / "location", JsonContent.Value("London")) } }

            delay(10) // advance virtual time so all delta broadcasts deliver

            // Both "name" and "location" must survive inside the merged "profile" object.
            val both = JsonContent.Object("name" to JsonContent.Value("Alice"), "location" to JsonContent.Value("London"))
            assertEquals(both, aliceDoc.state.value[profile])
            assertEquals(both, bobDoc.state.value[profile])
        }
}
