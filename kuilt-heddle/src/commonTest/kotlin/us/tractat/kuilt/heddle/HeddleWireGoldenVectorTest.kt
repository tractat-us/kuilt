@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.heddle

import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The committed bytes of what one [HeddleNode] sends another: the ledger it gossips and the demand
 * board it broadcasts (#2557). A round trip through one serializer passes whatever the bytes are.
 *
 * `HeddleControlLogCodecTest` pins the third form, the control log. `EntitlementLedgerCanonicalEncodingTest`
 * pins the order of the ledger's entries. Its counters all hold one value, so it cannot tell two
 * same-shaped fields apart, and it has one [Lifecycle]. Here every field holds a value of its own,
 * every lifecycle appears, and the bytes are read back through [ReplicatedLedgerSerializer], which
 * is how a peer reads them.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class HeddleWireGoldenVectorTest {

    @Test
    fun aGossipedLedgerIsItsCommittedBytesBothWays() = assertAll(
        { assertEquals(LEDGER, Cbor.encodeToByteArray(ReplicatedLedgerSerializer, ledger).toHexString()) },
        { assertEquals(ledger, Cbor.decodeFromByteArray(ReplicatedLedgerSerializer, LEDGER.hexToByteArray())) },
    )

    /** Every field after `transfers` has a default, so a ledger without them is written, and read, without them. */
    @Test
    fun aLedgerWithoutItsOptionalFieldsIsItsCommittedBytesBothWays() = assertAll(
        { assertEquals(SHORT_LEDGER, Cbor.encodeToByteArray(ReplicatedLedgerSerializer, shortLedger).toHexString()) },
        { assertEquals(shortLedger, Cbor.decodeFromByteArray(ReplicatedLedgerSerializer, SHORT_LEDGER.hexToByteArray())) },
    )

    /** One peer present and one departed, whose entry holds a null board. */
    @Test
    fun aDemandBroadcastIsItsCommittedBytesBothWays() = assertAll(
        { assertEquals(DEMAND, Cbor.encodeToByteArray(demandSerializer, demand).toHexString()) },
        { assertEquals(demand, decodeDemand(DEMAND.hexToByteArray())) },
    )

    /**
     * The two exceptions are fields a peer never sends. `forgotten` is one writer's own act, and
     * [ReplicatedLedgerSerializer] refuses it. `floor` is v0.7.4's gauge, which this build refuses.
     */
    @Test
    fun theVectorsWriteEveryFieldAPeerSends() = assertAll(
        {
            assertEquals(
                listOf(
                    "us.tractat.kuilt.heddle.EntitlementLedger.forgotten",
                    "us.tractat.kuilt.heddle.Gauge.floor",
                ),
                fieldsLeftOut(ReplicatedLedgerSerializer, ledger),
            )
        },
        { assertEquals(emptyList(), fieldsLeftOut(demandSerializer, demand)) },
        { assertEquals(Lifecycle.entries.toSet(), LIFECYCLES.values.toSet(), "every lifecycle name is on the wire") },
    )

    private companion object {
        val P = ReplicaId("p")
        val Q = ReplicaId("q")
        val EDGE = AttachmentId("e1")
        val PATH = PathKey.of(EDGE)
        val LIFECYCLES = mapOf(
            EDGE to Lifecycle.ACTIVE,
            AttachmentId("e2") to Lifecycle.CLOSING,
            AttachmentId("e3") to Lifecycle.PREPARED,
            AttachmentId("e4") to Lifecycle.RETIRED,
        )

        val demandSerializer = EphemeralMap.serializer(DemandBoard.serializer())

        fun counter(count: Long): GCounter = GCounter.of(Q to count)

        val shortLedger = EntitlementLedger.of(
            records = mapOf(EDGE to setOf(AttachmentRecord(EDGE, GroupId("root"), GroupId("child"), Weight.of(2, 3)))),
            minted = mapOf(MintId("m") to MintRecord(GroupId("root"), P, 1_000L)),
            issued = mapOf(EDGE to counter(101)),
            returned = mapOf(EDGE to counter(102)),
            leafSpent = mapOf(EDGE to counter(103)),
            rollupSpent = mapOf(EDGE to counter(104)),
            transfers = mapOf(PATH to mapOf(P to counter(105))),
        )

        val ledger = shortLedger.piece(
            EntitlementLedger.of(
                lifecycle = LIFECYCLES,
                issuedRelocIn = mapOf(EDGE to counter(106)),
                leafRelocIn = mapOf(EDGE to counter(107)),
                leafRelocOut = mapOf(EDGE to counter(108)),
                rollupRelocIn = mapOf(EDGE to counter(109)),
                rollupRelocOut = mapOf(EDGE to counter(110)),
                gauges = mapOf(EDGE to Gauge(folded = 111L, ticksHigh = 1L, ticksLow = 112L)),
                transferRelocIn = mapOf(PATH to mapOf(P to counter(113))),
                transferRelocOut = mapOf(PATH to mapOf(P to counter(114))),
            ),
        )

        val demand = EphemeralMap.empty<DemandBoard>()
            .put(P, DemandBoard(mapOf(EDGE to Demand(targetOutstanding = 5L, maximumUsefulGrant = 300L))), clock = 7L)
            .leave(Q, clock = 9L)

        const val SHORT_LEDGER =
            "bf677265636f726473bf6265319fbf62696462653166706172656e7464726f6f74656368696c64656368696c64667765" +
                "69676874bf696e756d657261746f72026b64656e6f6d696e61746f7203ffffffff666d696e746564bf616dbf64726f6f" +
                "7464726f6f7466686f6c646572617066616d6f756e741903e8ffff66697373756564bf626531bf66636f756e7473bf61" +
                "711865ffffff6872657475726e6564bf626531bf66636f756e7473bf61711866ffffff696c6561665370656e74bf6265" +
                "31bf66636f756e7473bf61711867ffffff6b726f6c6c75705370656e74bf626531bf66636f756e7473bf61711868ffff" +
                "ff697472616e7366657273bf626531bf6170bf66636f756e7473bf61711869ffffffffff"
        const val LEDGER =
            "bf677265636f726473bf6265319fbf62696462653166706172656e7464726f6f74656368696c64656368696c64667765" +
                "69676874bf696e756d657261746f72026b64656e6f6d696e61746f7203ffffffff666d696e746564bf616dbf64726f6f" +
                "7464726f6f7466686f6c646572617066616d6f756e741903e8ffff66697373756564bf626531bf66636f756e7473bf61" +
                "711865ffffff6872657475726e6564bf626531bf66636f756e7473bf61711866ffffff696c6561665370656e74bf6265" +
                "31bf66636f756e7473bf61711867ffffff6b726f6c6c75705370656e74bf626531bf66636f756e7473bf61711868ffff" +
                "ff697472616e7366657273bf626531bf6170bf66636f756e7473bf61711869ffffffff696c6966656379636c65bf6265" +
                "316641435449564562653267434c4f53494e476265336850524550415245446265346752455449524544ff6d69737375" +
                "656452656c6f63496ebf626531bf66636f756e7473bf6171186affffff6b6c65616652656c6f63496ebf626531bf6663" +
                "6f756e7473bf6171186bffffff6c6c65616652656c6f634f7574bf626531bf66636f756e7473bf6171186cffffff6d72" +
                "6f6c6c757052656c6f63496ebf626531bf66636f756e7473bf6171186dffffff6e726f6c6c757052656c6f634f7574bf" +
                "626531bf66636f756e7473bf6171186effffff66676175676573bf626531bf66666f6c646564186f697469636b734869" +
                "676801687469636b734c6f771870ffff6f7472616e7366657252656c6f63496ebf626531bf6170bf66636f756e7473bf" +
                "61711871ffffffff707472616e7366657252656c6f634f7574bf626531bf6170bf66636f756e7473bf61711872ffffff" +
                "ffff"
        const val DEMAND =
            "bf67656e7472696573bf6170bf6576616c7565bf6770657245646765bf626531bf717461726765744f75747374616e64" +
                "696e6705726d6178696d756d55736566756c4772616e7419012cffffff65636c6f636b07ff6171bf6576616c7565a065" +
                "636c6f636b09ffffff"
    }
}
