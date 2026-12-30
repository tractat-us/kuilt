@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.cluster

import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The committed bytes of what the servers of a cluster send each other (#2557): a relayed Raft
 * message, a routed unicast and the roster of players behind one server. Each is written and read
 * by the codec its sender uses.
 *
 * The Raft message inside a [RaftRelay] is opaque here. `RaftFrameGoldenVectorTest` in `:kuilt-raft`
 * pins those.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a server on
 * the last release does with the new bytes, and what this build does with that release's. If they
 * can no longer read each other, the wire needs a new version or the change needs another shape.
 * Only then write the new vector, and keep the old bytes in the test beside it: as a form this
 * build still reads, or as one it refuses.
 */
class ClusterWireGoldenVectorTest {

    /** Both sides of the range that CBOR writes in one byte. A list of numbers and a byte string differ most outside it. */
    private val payload = byteArrayOf(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte())

    @Test
    fun aRaftRelayIsItsCommittedBytesBothWays() {
        val relay = RaftRelay(origin = NodeId("server-a"), dest = NodeId("player-1"), bytes = payload)
        assertAll(
            { assertEquals(RAFT_RELAY, RaftRelay.encode(relay).toHexString()) },
            { assertEquals(relay, RaftRelay.decode(RAFT_RELAY.hexToByteArray())) },
            { assertEquals(emptyList(), fieldsLeftOut(RaftRelay.serializer(), relay), "a new field needs a vector") },
        )
    }

    @Test
    fun aRoutingEnvelopeIsItsCommittedBytesBothWays() {
        val envelope = RoutingEnvelope(recipient = PeerId("player-1"), payload = payload)
        val read = RoutingEnvelope.decode(ROUTING_ENVELOPE.hexToByteArray())
        assertAll(
            { assertEquals(ROUTING_ENVELOPE, RoutingEnvelope.encode(envelope).toHexString()) },
            { assertEquals(envelope.recipient, read.recipient) },
            { assertContentEquals(envelope.payload, read.payload) },
            { assertEquals(emptyList(), fieldsLeftOut(RoutingEnvelope.serializer(), envelope), "a new field needs a vector") },
        )
    }

    /** What a later build may add to either envelope, as long as this one can do without it (#4572). */
    @Test
    fun aFieldNobodyKnowsIsSkippedInBothEnvelopes() {
        val strict = Cbor { alwaysUseByteString = true }
        assertAll(
            {
                assertUnknownFieldsAreSkipped(RaftRelay.serializer(), listOf(RAFT_RELAY.hexToByteArray()), strict) {
                    RaftRelay.encode(RaftRelay.decode(it))
                }
            },
            {
                assertUnknownFieldsAreSkipped(RoutingEnvelope.serializer(), listOf(ROUTING_ENVELOPE.hexToByteArray()), strict) {
                    RoutingEnvelope.encode(RoutingEnvelope.decode(it))
                }
            },
        )
    }

    /**
     * Before #2747 both envelopes wrote their bytes as a list of numbers. Every frame has such bytes, even if there are none in it, so
     * none is read by halves: each build refuses all of the other's.
     */
    @Test
    fun aBuildFromBeforeByteStringsAndThisOneRefuseEachOther() {
        assertAll(
            { assertTrue(payload.any { it in -24..23 } && payload.any { it !in -24..23 }, "rig: crosses the short range") },
            { assertContentEquals(payload, listOfNumbers.decodeFromByteArray<RaftRelay>(OLD_RAFT_RELAY.hexToByteArray()).bytes, "rig") },
            {
                val old = listOfNumbers.decodeFromByteArray<RoutingEnvelope>(OLD_ROUTING_ENVELOPE.hexToByteArray())
                assertContentEquals(payload, old.payload, "rig")
            },
            { assertRefused("the old relay") { RaftRelay.decode(OLD_RAFT_RELAY.hexToByteArray()) } },
            { assertRefused("the old envelope") { RoutingEnvelope.decode(OLD_ROUTING_ENVELOPE.hexToByteArray()) } },
            { assertRefused("the new relay") { listOfNumbers.decodeFromByteArray<RaftRelay>(RAFT_RELAY.hexToByteArray()) } },
            { assertRefused("the new envelope") { listOfNumbers.decodeFromByteArray<RoutingEnvelope>(ROUTING_ENVELOPE.hexToByteArray()) } },
        )
    }

    @Test
    fun anEnvelopeWithNoBytesInItIsRefusedAcrossThatChangeToo() {
        val relay = RaftRelay(NodeId("server-a"), NodeId("player-1"), ByteArray(0))
        val envelope = RoutingEnvelope(PeerId("player-1"), ByteArray(0))
        assertAll(
            { assertRefused("the old relay") { RaftRelay.decode(listOfNumbers.encodeToByteArray(relay)) } },
            { assertRefused("the old envelope") { RoutingEnvelope.decode(listOfNumbers.encodeToByteArray(envelope)) } },
            { assertRefused("the new relay") { listOfNumbers.decodeFromByteArray<RaftRelay>(RaftRelay.encode(relay)) } },
            { assertRefused("the new envelope") { listOfNumbers.decodeFromByteArray<RoutingEnvelope>(RoutingEnvelope.encode(envelope)) } },
        )
    }

    private fun assertRefused(what: String, read: () -> Any) {
        assertFailsWith<SerializationException>(what) { read() }
    }

    /** The codec of both envelopes before #2747. */
    private val listOfNumbers = Cbor { ignoreUnknownKeys = true }

    /**
     * A roster is written in the set's own order, so two equal ones can differ on the wire. A
     * receiver reads either as the same roster.
     */
    @Test
    fun aCoreRosterIsItsCommittedBytesBothWays() {
        val one = NodeId("player-1")
        val two = NodeId("player-2")
        assertAll(
            { assertEquals(ROSTER, encodeRoster(setOf(two, one)).toHexString()) },
            { assertEquals(ROSTER_OTHER_ORDER, encodeRoster(setOf(one, two)).toHexString()) },
            { assertEquals(setOf(one, two), decodeRoster(ROSTER.hexToByteArray())) },
            { assertEquals(setOf(one, two), decodeRoster(ROSTER_OTHER_ORDER.hexToByteArray())) },
            { assertEquals(EMPTY_ROSTER, encodeRoster(emptySet()).toHexString()) },
            { assertEquals(emptySet(), decodeRoster(EMPTY_ROSTER.hexToByteArray())) },
        )
    }

    private companion object {
        // wire vectors: the frames of a cluster
        const val RAFT_RELAY =
            "bf666f726967696e687365727665722d61646465737468706c617965722d31656279746573460017187f80ffff"
        const val ROUTING_ENVELOPE = "bf69726563697069656e7468706c617965722d31677061796c6f6164460017187f80ffff"
        const val ROSTER = "9f68706c617965722d3268706c617965722d31ff"
        const val ROSTER_OTHER_ORDER = "9f68706c617965722d3168706c617965722d32ff"
        // end of wire vectors
        // not wire vectors: from before the floor
        const val OLD_RAFT_RELAY =
            "bf666f726967696e687365727665722d61646465737468706c617965722d316562797465739f00171818187f387f20ffff"
        const val OLD_ROUTING_ENVELOPE = "bf69726563697069656e7468706c617965722d31677061796c6f61649f00171818187f387f20ffff"
        const val EMPTY_ROSTER = "9fff"
    }
}
