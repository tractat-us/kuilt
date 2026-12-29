@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, QuilterInternalApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A write to a [Quilter] from the transform of another write to it is refused (#4819).
 *
 * Both would start from the same state. So two adds to an [ORSet] take the same name, and each deletes the other, and two
 * increments of a [GCounter] count once.
 */
class QuilterWriteInTransformTest {

    @Test
    fun `an add inside an add does not delete both`() = runTest(UnconfinedTestDispatcher()) {
        val list = quilter(ORSet.empty(), ORSet.serializer(String.serializer()))

        assertFailsWith<IllegalStateException> {
            list.mutate { outer ->
                list.mutate { it.add(list.replica, "milk") }
                outer.add(list.replica, "bread")
            }
        }
        list.mutate { it.add(list.replica, "milk") }
        list.mutate { it.add(list.replica, "bread") }
        assertEquals(setOf("milk", "bread"), list.state.value.elements)
    }

    @Test
    fun `every way to write is refused inside either transform`() = runTest(UnconfinedTestDispatcher()) {
        val writes = mapOf<String, (Quilter<GCounter>) -> Unit>(
            "apply" to { it.apply(it.state.value.inc(it.replica)) },
            "applyIfOpen" to { it.applyIfOpen(it.state.value.inc(it.replica)) },
            "mutate" to { q -> q.mutate { it.inc(q.replica) } },
            "mutateOrSkip" to { q -> q.mutateOrSkip { it.inc(q.replica) } },
            "mutateOrSkip that declines" to { q -> q.mutateOrSkip { null } },
            "writeWithoutPublishing" to { q -> q.writeWithoutPublishing { q.mutate { it.inc(q.replica) } } },
        )
        val tallies = writes.mapValues { quilter(GCounter.ZERO, GCounter.serializer()) }
        assertAll(
            *writes.map { (name, write) ->
                {
                    val tally = tallies.getValue(name)
                    val inMutate = assertFailsWith<IllegalStateException>("$name in mutate") {
                        tally.mutate { write(tally); it.inc(tally.replica) }
                    }
                    assertFailsWith<IllegalStateException>("$name in mutateOrSkip") {
                        tally.mutateOrSkip { write(tally); it.inc(tally.replica) }
                    }
                    assertTrue("once that call has returned" in inMutate.message.orEmpty(), "says what to do: ${inMutate.message}")
                    assertEquals(0L, tally.state.value.value, "$name wrote nothing")
                    // The refusal is over with the transform, also one that threw.
                    tally.mutate { it.inc(tally.replica) }
                    assertEquals(1L, tally.state.value.value, "a write after $name")
                }
            }.toTypedArray(),
        )
    }

    /** The outer write stands, since nothing was written beside it. */
    @Test
    fun `a transform that catches the refusal still writes`() = runTest(UnconfinedTestDispatcher()) {
        val tally = quilter(GCounter.ZERO, GCounter.serializer())
        tally.mutate {
            assertFailsWith<IllegalStateException> { tally.mutate { it.inc(tally.replica) } }
            assertFailsWith<IllegalStateException>("still refused") { tally.mutate { it.inc(tally.replica) } }
            it.inc(tally.replica)
        }
        assertEquals(1L, tally.state.value.value)
    }

    @Test
    fun `a transform may write another quilter, and writeWithoutPublishing may write twice`() = runTest(UnconfinedTestDispatcher()) {
        val tally = quilter(GCounter.ZERO, GCounter.serializer())
        val other = quilter(GCounter.ZERO, GCounter.serializer())
        tally.mutate { state ->
            other.mutate { it.inc(other.replica) }
            state.inc(tally.replica)
        }
        tally.writeWithoutPublishing {
            tally.mutate { it.inc(tally.replica) }
            tally.apply(tally.current.inc(tally.replica))
        }
        tally.publish()
        assertAll(
            { assertEquals(1L, other.state.value.value) },
            { assertEquals(3L, tally.state.value.value) },
        )
    }

    private suspend fun <S : Quilted<S>> TestScope.quilter(initial: S, serializer: KSerializer<S>): Quilter<S> = Quilter(
        seam = InMemoryLoom().host(Pattern("write-in-transform")),
        initial = initial,
        valueSerializer = serializer,
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = virtualClock(backgroundScope),
        random = Random(1),
    )
}
