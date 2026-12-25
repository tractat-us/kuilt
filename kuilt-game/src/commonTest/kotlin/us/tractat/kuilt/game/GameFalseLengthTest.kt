@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.game

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.raft.ClientId
import us.tractat.kuilt.raft.DedupKey
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll

/** An array that states 2^31 - 1 items and holds none. */
private val FALSE_LENGTH = byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)

/**
 * A peer's voter list or committed action with a false length is refused, not allocated for.
 *
 * The refusal is told apart by its message: the plain format also throws, once it has made room for the items.
 */
class GameFalseLengthTest {
    @Test
    fun aVoterListIsRefused() = assertRefused { decodeVoterList(FALSE_LENGTH.toHexString()) }

    @Test
    fun aCommittedActionIsRefusedInTheDefaultFormatAndInACborTheCallerGave() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val names = ListSerializer(String.serializer())
        val sequencers = listOf<(FakeRaftNode) -> TurnSequencer<List<String>>>(
            { TurnSequencer(it, names) },
            { TurnSequencer(it, names, Cbor { ignoreUnknownKeys = true }) },
        )
        for (sequencer in sequencers) {
            val node = FakeRaftNode()
            node.pushCommitted(LogEntry(index = 1L, term = 1L, command = FALSE_LENGTH, dedupKey = DedupKey(ClientId("peer"), 1L)))
            val refusal = assertFailsWith<SerializationException> { sequencer(node).events.first() }
            assertContains(refusal.message.orEmpty(), "refused CBOR")
        }
    }

    private fun assertRefused(decode: () -> Unit) =
        assertContains(assertFailsWith<SerializationException> { decode() }.message.orEmpty(), "refused CBOR")
}
