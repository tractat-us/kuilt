package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.modules.SerializersModule
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [Quilter]'s state root is computed once per state value, not once per digest (#3617).
 *
 * Computing a root encodes the whole state. [CountingFormat] counts the state's encodes, so the
 * assertions count root computations rather than inferring them from timing or allocation. A whole
 * state sent encodes it too, so the first-contact one is counted before the digests on trial.
 */
class QuilterStateRootCacheTest {
    private val msgSer = QuiltCodec(GSet.serializer(String.serializer()))
    private val self = PeerId("self")
    private val peer = PeerId("peer-1")

    private class CountingFormat(private val delegate: BinaryFormat = Cbor) : BinaryFormat {
        var stateEncodes = 0
            private set

        override val serializersModule: SerializersModule get() = delegate.serializersModule

        override fun <T> encodeToByteArray(serializer: SerializationStrategy<T>, value: T): ByteArray {
            stateEncodes++
            return delegate.encodeToByteArray(serializer, value)
        }

        override fun <T> decodeFromByteArray(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T =
            delegate.decodeFromByteArray(deserializer, bytes)
    }

    private fun rootDigest(root: Long): ByteArray =
        msgSer.encode(QuiltMessage.VectorDigest(sender = ReplicaId(peer.value), root = root, seen = SEEN_ELSEWHERE))

    /** The root an uncached computation gives: the hash of the state's bytes, written out independently. */
    private fun rootOf(state: GSet<String>): Long =
        fnv1a64(Cbor.encodeToByteArray(msgSer.stateSerializer, state))

    @Test
    fun `digests sent and received at one state encode the root once`() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val format = CountingFormat()
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = Quilter(
                replica = ReplicaId(self.value),
                seam = seam,
                initial = GSet.of("a", "b"),
                stateSerializer = msgSer.stateSerializer,
                scope = backgroundScope,
                config = QuilterConfig(expectVirtualTime = true, fullStateRetryLimit = 0),
                binaryFormat = format,
                random = Random(7),
                clock = MonotonicMillis { testScheduler.currentTime },
            )
            testScheduler.runCurrent()

            val firstContact = format.stateEncodes
            quilter.sendDigestForTest(peer)
            quilter.sendDigestForTest(peer)
            seam.deliver(peer, rootDigest(rootOf(GSet.of("a", "b"))))
            seam.deliver(peer, rootDigest(rootOf(GSet.of("other"))))
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(2, firstContact, "first contact encodes the state for its digest and for the whole state") },
                // Without the cache this is four more, one for each digest.
                { assertEquals(firstContact, format.stateEncodes, "encodes across every digest at one state") },
            )
        }

    @Test
    fun `a write replaces the cached root with the root of the new state`() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val format = CountingFormat()
            val quilter = Quilter(
                replica = ReplicaId(self.value),
                seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer)),
                initial = GSet.of("a"),
                stateSerializer = msgSer.stateSerializer,
                scope = backgroundScope,
                config = QuilterConfig(expectVirtualTime = true, fullStateRetryLimit = 0),
                binaryFormat = format,
                random = Random(7),
                clock = MonotonicMillis { testScheduler.currentTime },
            )
            testScheduler.runCurrent()
            val rootBefore = quilter.stateRootForTest()

            quilter.apply(Patch(GSet.of("b")))
            val rootAfter = quilter.stateRootForTest()
            val rootAgain = quilter.stateRootForTest()

            assertAll(
                { assertEquals(rootOf(GSet.of("a")), rootBefore, "root before the write") },
                { assertEquals(rootOf(GSet.of("a", "b")), rootAfter, "root after the write is the new state's") },
                { assertEquals(rootAfter, rootAgain, "a second read at the same state") },
            )
        }
}
