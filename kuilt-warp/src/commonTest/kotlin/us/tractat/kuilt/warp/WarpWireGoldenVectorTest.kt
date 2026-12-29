@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.warp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.elementNames
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The committed bytes of what one [WarpNode] sends another (#2557): a task, its result, a compile
 * request, a bobbin fetch, a line of the bobbin manifest and the capability board. `WarpStatsCanonicalEncodingTest` pins the stats.
 *
 * A task and a result travel inside a queue or results board, whose own encoding `:kuilt-crdt` and
 * `:kuilt-quilter` pin. [aNodeSendsTheCommittedBytes] and [anExchangeSendsTheCommittedBytes] find
 * the vectors in frames a real node and a real exchange sent, so a new codec at the sender shows.
 *
 * The `ByteArray` in a task or a result is a byte string, as a `Quilter` writes it. In a fetch, which warp sends itself, it is a list of
 * numbers, two bytes for most values.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class WarpWireGoldenVectorTest {

    /** Both sides of the range CBOR writes in one byte. */
    private val payload = byteArrayOf(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte())

    private val task = TaskDescriptor(
        op = OpId("resize"),
        args = payload,
        traceparent = "00-trace-span-01",
        pinnedOwner = PeerId("peer-b"),
        lane = Lane("batch"),
        affinity = (Affinity.has("GPU") or Affinity.attr("region", "us-east")) and not(Affinity.Anywhere),
    )

    private val fetches: Map<String, FetchMessage> = mapOf(
        REQUEST to FetchMessage.Request(BobbinHash("ab12")),
        RESPONSE to FetchMessage.Response(BobbinHash("ab12"), payload),
    )

    private val compiles: Map<String, CompileRequest> = mapOf(
        COMPILE_JVM to CompileRequest(BobbinHash("ab12"), Target.Jvm, OptLevel.O0),
        COMPILE_BROWSER to CompileRequest(BobbinHash("ab12"), Target.Browser, OptLevel.O2),
        COMPILE_MACOS to CompileRequest(BobbinHash("ab12"), Target.MacosArm64, OptLevel.O3),
        COMPILE_IOS to CompileRequest(BobbinHash("ab12"), Target.IosArm64, OptLevel.Oz),
    )

    private val caps = CapSet(
        tokens = linkedSetOf("GPU", "AVX512"),
        attributes = linkedMapOf("region" to "us-east", "tier" to "1"),
    )

    /** One peer present and one departed. The null [CapSet] of the departed one is written as an empty map, `a0`. */
    private val board = EphemeralMap.empty<CapSet>()
        .put(ReplicaId("peer-a"), caps, clock = (1L shl 32) + 7)
        .leave(ReplicaId("peer-b"), clock = 3)

    private val boardSerializer = EphemeralMap.serializer(CapSet.serializer())

    /**
     * [TaskDescriptor.args] is written even when it is empty. Its default is a new array each time,
     * and arrays compare by identity, so the encoder never sees the field at its default.
     */
    @Test
    fun aTaskIsItsCommittedBytesBothWays() = assertAll(
        { assertBothWays(TASK, TaskDescriptor.serializer(), task) },
        { assertBothWays(SHORT_TASK, TaskDescriptor.serializer(), TaskDescriptor(OpId("resize"))) },
        { assertEquals(emptyList(), fieldsLeftOut(TaskDescriptor.serializer(), task), "a new field needs a vector") },
        { assertEquals(emptyList(), variantsMissing(Affinity.serializer(), TASK), "a new variant needs a vector") },
    )

    @Test
    fun aResultIsItsCommittedBytesBothWays() {
        val failure = OpResult.failure("no such op")
        assertAll(
            { assertBothWays(RESULT, OpResult.serializer(), OpResult(payload)) },
            { assertBothWays(FAILED_RESULT, OpResult.serializer(), failure) },
            { assertEquals(emptyList(), fieldsLeftOut(OpResult.serializer(), failure), "a new field needs a vector") },
        )
    }

    @Test
    fun aFetchMessageIsItsCommittedBytesBothWays() = assertAll(
        *fetches.map { (hex, message) ->
            {
                assertEquals(hex, Cbor.encodeToByteArray(FetchMessage.serializer(), message).toHexString())
                assertEquals(message, decodeFetchMessage(Swatch(hex.hexToByteArray())))
                assertEquals(emptyList(), fieldsLeftOut(FetchMessage.serializer(), message), "a new field needs a vector")
            }
        }.toTypedArray(),
        { assertEquals(emptyList(), variantsMissing(FetchMessage.serializer(), REQUEST + RESPONSE), "a new variant needs a vector") },
    )

    @Test
    fun aCompileRequestIsItsCommittedBytesBothWays() = assertAll(
        *compiles.map { (hex, request) ->
            {
                assertEquals(hex, request.encode().toHexString())
                assertEquals(request, CompileRequest.decode(hex.hexToByteArray()))
                assertEquals(emptyList(), fieldsLeftOut(CompileRequest.serializer(), request), "a new field needs a vector")
            }
        }.toTypedArray(),
        { assertEquals(Target.entries, compiles.values.map { it.target }, "one vector for each target") },
        { assertEquals(OptLevel.entries, compiles.values.map { it.optLevel }, "one vector for each level") },
    )

    /** A raw bobbin's null [BobbinMeta.variantOf] is written as an empty map, `a0`. */
    @Test
    fun aManifestEntryIsItsCommittedBytesBothWays() {
        val variant = BobbinMeta(BobbinHash("cd34"), VariantKey(BobbinHash("ab12"), Target.Jvm, OptLevel.O0))
        assertAll(
            { assertBothWays(RAW_BOBBIN, BobbinMeta.serializer(), BobbinMeta(BobbinHash("ab12"), variantOf = null)) },
            { assertBothWays(COMPILED_BOBBIN, BobbinMeta.serializer(), variant) },
            { assertEquals(emptyList(), fieldsLeftOut(BobbinMeta.serializer(), variant), "a new field needs a vector") },
        )
    }

    @Test
    fun aCapabilityBoardIsItsCommittedBytesBothWays() = assertAll(
        { assertEquals(BOARD, Cbor.encodeToByteArray(boardSerializer, board).toHexString()) },
        { assertEquals(board, decodeCapabilities(BOARD.hexToByteArray())) },
        { assertEquals(emptyList(), fieldsLeftOut(boardSerializer, board), "a new field needs a vector") },
    )

    /** A [CapSet] is written in its own collections' order, so two equal ones can differ on the wire. Both read the same. */
    @Test
    fun equalCapabilitiesAreWrittenInTheirOwnOrder() {
        val reversed = CapSet(
            tokens = linkedSetOf("AVX512", "GPU"),
            attributes = linkedMapOf("tier" to "1", "region" to "us-east"),
        )
        assertAll(
            { assertEquals(caps, reversed) },
            { assertNotEquals(CAPS, CAPS_OTHER_ORDER) },
            { assertBothWays(CAPS, CapSet.serializer(), caps) },
            { assertBothWays(CAPS_OTHER_ORDER, CapSet.serializer(), reversed) },
        )
    }

    @Test
    fun aNodeSendsTheCommittedBytes() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val self = PeerId("peer-a")
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, PeerId("peer-b")))
        val node = WarpNode(
            selfId = self,
            seam = seam,
            rosterFlow = MutableStateFlow(setOf(self, PeerId("peer-b"))),
            scope = backgroundScope,
            quilterConfig = QuilterConfig(expectVirtualTime = true),
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            registry = OpRegistry().apply { register(OpId("echo")) { it } },
            epoch = 1L,
            replicationClock = MonotonicMillis { testScheduler.currentTime },
        )
        node.enqueue(TaskId("for-peer-b"), task)
        node.enqueueLocal(TaskId("for-me"), TaskDescriptor(OpId("echo"), payload))
        node.advertiseCapabilities(caps)
        testScheduler.advanceTimeBy(ONE_SECOND)
        runCurrent()
        assertAll(
            { assertTrue(seam.sent(TASK), "the queue must carry the task's committed bytes") },
            { assertTrue(seam.sent(RESULT), "the results board must carry the result's committed bytes") },
            { assertTrue(seam.sent(CAPS), "the broadcast must carry the capabilities' committed bytes") },
        )
        node.close()
    }

    @Test
    fun anExchangeSendsTheCommittedBytes() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val asking = FakeSeam(selfId = PeerId("peer-a"), initialPeers = setOf(PeerId("peer-a"), PeerId("peer-b")))
        val holding = FakeSeam(selfId = PeerId("peer-b"), initialPeers = setOf(PeerId("peer-a"), PeerId("peer-b")))
        val holder = exchange(holding)
        val hash = holder.put(payload)
        val compiled = holder.putVariant(byteArrayOf(1), VariantKey(BobbinHash("ab12"), Target.Jvm, OptLevel.O0))
        val asker = exchange(asking)
        backgroundScope.launch { asker.fetch(hash) }
        runCurrent()
        asking.broadcasts.forEach { holding.deliver(from = PeerId("peer-a"), payload = it) }
        runCurrent()
        // The vectors name a short hash. A real one is 64 characters.
        val realHash = hash.value.cborText()
        assertAll(
            { assertTrue(asking.sent(REQUEST.replace(SHORT_HASH, realHash)), "the request's committed bytes") },
            { assertTrue(holding.sent(RESPONSE.replace(SHORT_HASH, realHash)), "the response's committed bytes") },
            { assertTrue(holding.sent(RAW_BOBBIN.replace(SHORT_HASH, realHash)), "the raw bobbin's manifest entry") },
            {
                val entry = COMPILED_BOBBIN.replace(COMPILED_HASH, compiled.value.cborText())
                assertTrue(holding.sent(entry), "the compiled bobbin's manifest entry")
            },
        )
    }

    private fun TestScope.exchange(seam: FakeSeam) = BobbinExchange(
        seam,
        Creel(),
        backgroundScope,
        QuilterConfig(expectVirtualTime = true),
        MonotonicMillis { testScheduler.currentTime },
    )

    private fun FakeSeam.sent(hex: String): Boolean =
        (broadcasts + directed.map { it.second }).any { hex in it.toHexString() }

    private val inAQuilter = Cbor { alwaysUseByteString = true }

    /** For the types a `Quilter` carries, in the `Cbor` it uses unless told otherwise. */
    private fun <T> assertBothWays(hex: String, serializer: KSerializer<T>, value: T) {
        assertEquals(hex, inAQuilter.encodeToByteArray(serializer, value).toHexString(), "$value")
        assertEquals(value, inAQuilter.decodeFromByteArray(serializer, hex.hexToByteArray()))
    }

    /** The variants of a sealed type whose tag is nowhere in [hex]. */
    private fun variantsMissing(sealed: KSerializer<*>, hex: String): List<String> =
        sealed.descriptor.getElementDescriptor(1).elementNames
            .filterNot { it.cborText() in hex }

    /** A CBOR text string of 24 to 255 bytes, which every tag and every real hash is. */
    private fun String.cborText(): String = "78" + length.toByte().toHexString() + encodeToByteArray().toHexString()

    private companion object {
        const val ONE_SECOND = 1_000L

        /** `ab12` as a CBOR text string. */
        const val SHORT_HASH = "6461623132"

        /** `cd34`, the same way. */
        const val COMPILED_HASH = "6463643334"

        const val TASK =
            "bf626f7066726573697a656461726773460017187f80ff6b7472616365706172656e747030302d74726163652d73" +
            "70616e2d30316b70696e6e65644f776e657266706565722d62646c616e6565626174636868616666696e6974799f78227573" +
            "2e747261637461742e6b75696c742e776172702e416666696e6974792e416e64bf657465726d739f9f782175732e74726163" +
            "7461742e6b75696c742e776172702e416666696e6974792e4f72bf657465726d739f9f782275732e747261637461742e6b75" +
            "696c742e776172702e416666696e6974792e486173bf65746f6b656e63475055ffff9f782375732e747261637461742e6b75" +
            "696c742e776172702e416666696e6974792e41747472bf636b657966726567696f6e6576616c75656775732d65617374ffff" +
            "ffffff9f782275732e747261637461742e6b75696c742e776172702e416666696e6974792e4e6f74bf647465726d9f782775" +
            "732e747261637461742e6b75696c742e776172702e416666696e6974792e416e797768657265bfffffffffffffffff"
        const val SHORT_TASK = "bf626f7066726573697a65646172677340ff"
        const val RESULT = "bf656279746573460017187f80ffff"
        const val FAILED_RESULT = "bf65627974657340656572726f726a6e6f2073756368206f70ff"
        const val REQUEST =
            "9f782a75732e747261637461742e6b75696c742e776172702e46657463684d6573736167652e52657175657374bf64686173" +
            "686461623132ffff"
        const val RESPONSE =
            "9f782b75732e747261637461742e6b75696c742e776172702e46657463684d6573736167652e526573706f6e7365bf646861" +
            "736864616231326562797465739f00171818187f387f20ffffff"
        const val RAW_BOBBIN = "bf646861736864616231326976617269616e744f66a0ff"
        const val COMPILED_BOBBIN =
            "bf646861736864636433346976617269616e744f66bf6a736f7572636548617368646162313266746172676574634a766d68" +
                "6f70744c6576656c624f30ffff"
        const val COMPILE_JVM = "bf6a736f7572636548617368646162313266746172676574634a766d686f70744c6576656c624f30ff"
        const val COMPILE_BROWSER = "bf6a736f75726365486173686461623132667461726765746742726f77736572686f70744c6576656c624f32ff"
        const val COMPILE_MACOS = "bf6a736f75726365486173686461623132667461726765746a4d61636f7341726d3634686f70744c6576656c624f33ff"
        const val COMPILE_IOS = "bf6a736f757263654861736864616231326674617267657468496f7341726d3634686f70744c6576656c624f7aff"
        const val CAPS =
            "bf66746f6b656e739f6347505566415658353132ff6a61747472696275746573bf66726567696f6e6775732d656173746474" +
            "6965726131ffff"
        const val CAPS_OTHER_ORDER =
            "bf66746f6b656e739f6641565835313263475055ff6a61747472696275746573bf6474696572613166726567696f6e677573" +
            "2d65617374ffff"
        const val BOARD =
            "bf67656e7472696573bf66706565722d61bf6576616c7565bf66746f6b656e739f6347505566415658353132ff6a61747472" +
            "696275746573bf66726567696f6e6775732d6561737464746965726131ffff65636c6f636b1b0000000100000007ff667065" +
            "65722d62bf6576616c7565a065636c6f636b03ffffff"
    }
}
