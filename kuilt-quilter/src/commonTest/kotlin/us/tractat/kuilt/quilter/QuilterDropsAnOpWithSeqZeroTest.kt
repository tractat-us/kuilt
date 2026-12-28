@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A peer's op with `seq` 0 costs its own frame and nothing else (#4746). It used to decode and then
 * throw inside the merge, which closed the [Quilter] of every peer it reached.
 */
class QuilterDropsAnOpWithSeqZeroTest {

    @Test
    fun theOthersGoOnReplicating() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val one = replicator(loom.host(Pattern("seq-zero")), backgroundScope)
        val other = replicator(loom.join(InMemoryTag("other")), backgroundScope)
        val faulty = loom.join(InMemoryTag("faulty"))
        testScheduler.advanceUntilIdle()

        faulty.broadcast(deltaWithSeqZero(ReplicaId(faulty.selfId.value)))
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), one.state.value.toList(), "the op is not merged")

        val (_, insert) = one.state.value.insertAt(one.replica, 0, "v")
        one.apply(Patch(Rga.empty<String>().apply(insert)))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("v"), one.state.value.toList())
        assertEquals(listOf("v"), other.state.value.toList())
    }

    private fun deltaWithSeqZero(sender: ReplicaId): ByteArray {
        val (good, _) = Rga.empty<String>().insertAt(sender, 0, "bad")
        val bytes = Cbor.encodeToByteArray(messages, QuiltMessage.Delta(sender, seq = 1L, delta = good)).toHexString()
        // `"seq": 1` as the last field of an id. The delta's own seq is followed by another field.
        val bad = bytes.replaceFirst("6373657101ff", "6373657100ff")
        check(bad != bytes) { "the op's seq was not found in $bytes" }
        return bad.hexToByteArray()
    }

    private fun replicator(seam: Seam, scope: CoroutineScope): Quilter<Rga<String>> =
        Quilter(
            replica = ReplicaId(seam.selfId.value),
            seam = seam,
            initial = Rga.empty(),
            messageSerializer = messages,
            scope = scope,
            config = QuilterConfig(expectVirtualTime = true),
            clock = virtualClock(scope),
            random = Random(1),
        )

    private companion object {
        val messages = QuiltMessage.serializer(Rga.wireSerializer(String.serializer()))
    }
}
