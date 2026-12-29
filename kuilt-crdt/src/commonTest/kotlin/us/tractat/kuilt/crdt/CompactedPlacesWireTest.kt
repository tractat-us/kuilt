package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The bytes of a [RgaOp.Compact] and a [FugueOp.Compact] (#4750). The form is explained at [PlacesSerializer].
 *
 * It is fixed from kuilt 0.8 on: change none of the vectors here. They are JSON where a reader should see the
 * numbers, and CBOR as `Quilter` sends it.
 */
@OptIn(ExperimentalSerializationApi::class)
class CompactedPlacesWireTest {

    private val a = ReplicaId("alice")
    private val b = ReplicaId("bob")
    private val rgas = Rga.wireSerializer(String.serializer())
    private val fugues = Fugue.wireSerializer(String.serializer())
    private val rgaOps = Rga.opSerializer(String.serializer())
    private val fugueOps = Fugue.opSerializer(String.serializer())

    /** Reads the maps with ids as keys that older builds wrote. */
    private val json = Json { allowStructuredMapKeys = true }

    // ── What each case looks like ────────────────────────────────────────────

    // wire vectors: the numbers of the places that removed elements keep
    @Test
    fun `an element alone`() = assertAll(
        { assertRga("""["alice"]""", "1, 7,3,1,1", mapOf(rga(7, a, 3) to RgaId.HEAD)) },
        { assertRga("""["alice","bob"]""", "1, 7,3,1, 3,2,4, 0", mapOf(rga(7, a, 3) to rga(5, b, 4))) },
        { assertFugue("""["alice"]""", "1, 7,3,2,1,0", mapOf(fugue(7, a, 3) to left(FugueId.HEAD))) },
        {
            assertFugue(
                """["alice","bob"]""", "1, 7,3,3, 3,2,4, 2,6,2, 0",
                mapOf(fugue(7, a, 3) to right(fugue(5, b, 4), fugue(1, a, 1))),
            )
        },
        { assertFugue("""["alice"]""", "1, 7,3,3,1,1", mapOf(fugue(7, a, 3) to right(FugueId.HEAD, FugueId.HEAD))) },
    )

    @Test
    fun `a run`() = assertAll(
        {
            assertRga(
                """["alice"]""", "1, 7,3,3,1,1",
                mapOf(rga(7, a, 3) to RgaId.HEAD, rga(8, a, 4) to rga(7, a, 3), rga(9, a, 5) to rga(8, a, 4)),
            )
        },
        {
            val next = fugue(2, b, 1)
            assertFugue(
                """["alice","bob"]""", "1, 7,3,7,1,1, 3,5,1, 0",
                mapOf(
                    fugue(7, a, 3) to right(FugueId.HEAD, next),
                    fugue(8, a, 4) to right(fugue(7, a, 3), next),
                    fugue(9, a, 5) to right(fugue(8, a, 4), next),
                ),
            )
        },
    )

    /** Two authors who type in turn, each in a place of their own: each clock grows by two. */
    @Test
    fun `two authors and a clock step of two`() = assertAll(
        {
            assertRga(
                """["alice","bob"]""", "1, 1,1,2,2,1, 1, 2,1,2,2,1",
                mapOf(
                    rga(1, a, 1) to RgaId.HEAD, rga(3, a, 2) to rga(1, a, 1),
                    rga(2, b, 1) to RgaId.HEAD, rga(4, b, 2) to rga(2, b, 1),
                ),
            )
        },
        {
            assertFugue(
                """["alice","bob"]""", "1, 1,1,5,2,1,0, 1, 2,1,5,2,1,0",
                mapOf(
                    fugue(1, a, 1) to right(FugueId.HEAD), fugue(3, a, 2) to right(fugue(1, a, 1)),
                    fugue(2, b, 1) to right(FugueId.HEAD), fugue(4, b, 2) to right(fugue(2, b, 1)),
                ),
            )
        },
    )

    /** A run ends where the seq, the step, the parent, the side or the right origin is another. */
    @Test
    fun `what ends a run`() {
        val first = fugue(1, a, 1) to right(FugueId.HEAD)
        val second = fugue(2, a, 2) to right(first.first)
        fun runs(third: Pair<FugueId, FuguePlace>): Long = packed(FugueOp.Compact(mapOf(first, second, third))).numbers.first()
        assertAll(
            { assertEquals(1, runs(fugue(3, a, 3) to right(second.first)), "none does") },
            { assertEquals(2, runs(fugue(3, a, 4) to right(second.first)), "seq") },
            { assertEquals(2, runs(fugue(4, a, 3) to right(second.first)), "step") },
            { assertEquals(2, runs(fugue(3, a, 3) to right(first.first)), "parent") },
            { assertEquals(2, runs(fugue(3, a, 3) to left(second.first)), "side") },
            { assertEquals(2, runs(fugue(3, a, 3) to right(second.first, first.first)), "right origin") },
        )
    }

    @Test
    fun `a run holds 32 elements and the next one goes on`() {
        val ids = (1L..33L).map { rga(it, a, it) }
        val places = ids.zip(listOf(RgaId.HEAD) + ids).toMap()
        assertRga("""["alice"]""", "2, 1,1,32,1,1, 1,1,1,2,1,1", places)
    }

    @Test
    fun `the bytes of a compacted list are fixed`() {
        val rga = Rga.empty<String>().insertAt(a, 0, "x").first.insertAt(a, 1, "y").first.insertAt(b, 2, "z").first
        val fugue = Fugue.empty<String>().insertAt(a, 0, "x").first.insertAt(a, 1, "y").first.insertAt(b, 2, "z").first
        val all = VersionVector.of(mapOf(a to 2L, b to 1L))
        val rgaCompacted = rga.removeFirst(2).first.compact(all, all, all)!!.first
        val fugueCompacted = fugue.removeAt(0)!!.first.removeAt(0)!!.first.compact(all, all, all)!!.first
        assertAll(
            { assertBytes(RGA_COMPACTED, rgas, rgaCompacted) },
            { assertBytes(FUGUE_COMPACTED, fugues, fugueCompacted) },
        )
    }

    // end of wire vectors

    // ── Logs that older builds wrote ─────────────────────────────────────────

    /** From #4750's list `[2, 1, 3]`, and one more. A build before 0.8 kept two records and wrote each as a map. */
    @Test
    fun `an Rga log that an older build compacted is read and its records are joined`() {
        val old = json.decodeFromString(rgas, OLD_RGA)
        val places = mapOf(rga(1, a, 1) to RgaId.HEAD, rga(3, a, 3) to rga(1, a, 1))
        val now = Rga.fromOps<String>(
            setOf(RgaOp.Insert(rga(2, a, 2), "2", RgaId.HEAD), RgaOp.Insert(rga(4, a, 4), "4", rga(3, a, 3)), RgaOp.Compact(places)),
            lamport = 4,
        )
        assertAll(
            { assertEquals(listOf("2", "4"), old.toList(), "in the order from before the compaction") },
            { assertEquals(now, old) },
            { assertEquals(1, old.compactOpCount) },
            { assertEquals(Json.encodeToString(rgas, now), Json.encodeToString(rgas, old)) },
        )
    }

    @Test
    fun `a Fugue log that an older build compacted is refused by name`() {
        fun refusal(block: () -> Unit) = assertFailsWith<SerializationException>(block = block).message.orEmpty()
        assertAll(
            { assertContains(refusal { Cbor.decodeFromByteArray(fugues, OLD_FUGUE.hexToByteArray()) }, "before 0.8 compacted this Fugue log") },
            { assertContains(refusal { Json.decodeFromString(fugueOps, """{"t":2,"pos":[]}""") }, "before 0.8 compacted this Fugue log") },
        )
    }

    // ── Input that nobody honest writes ──────────────────────────────────────

    @Test
    fun `any places are read back as they were`() {
        repeat(500) { seed ->
            val random = Random(seed)
            val rgaPlaces = anyIds(random).map { (l, r, s) -> rga(l, r, s) }.withAnyPlace(random, RgaId.HEAD) { it }
            val fuguePlaces = anyIds(random).map { (l, r, s) -> fugue(l, r, s) }.withAnyPlace(random, FugueId.HEAD) { parent ->
                FuguePlace(parent, if (random.nextBoolean()) FugueSide.Left else FugueSide.Right, listOf(null, FugueId.HEAD, parent).random(random))
            }
            assertRoundTrip("seed $seed", RgaPlacesSerializer, rgaPlaces)
            assertRoundTrip("seed $seed", FuguePlacesSerializer, fuguePlaces)
        }
    }

    @Test
    fun `a record that claims what it does not hold is refused before anything is made of it`() = assertAll(
        { assertRefused("a run of 33 elements", 1, 1, 1, 33, 1, 1) },
        { assertRefused("a run of ${Long.MAX_VALUE} elements", 1, 1, 1, Long.MAX_VALUE, 1, 1) },
        { assertRefused("a run of 0 elements", 1, 1, 1, 0, 1, 1) },
        { assertRefused("a run of -1 elements", 1, 1, 1, -1, 1, 1) },
        { assertRefused("${Long.MAX_VALUE} runs", Long.MAX_VALUE, 1, 1, 1, 1) },
        { assertRefused("2 runs", 2, 1, 1, 1, 1) },
        { assertRefused("-1 runs", -1) },
        { assertRefused("cut short", 1, 1, 1, 2, 1) },
        { assertRefused("cut short") },
        { assertRefused("2 numbers are left over", 1, 1, 1, 1, 1, 9, 9) },
        { assertRefused("no author 3", 1, 1, 1, 1, 3, 1, 1) },
        { assertRefused("no author ${Long.MIN_VALUE}", 1, 1, 1, 1, Long.MIN_VALUE, 1, 1) },
        { assertRefused("no predecessor", 1, 1, 1, 1, 0) },
        { assertRefused("two places", 2, 1, 1, 1, 1, 0, 0, 1, 1) },
        { assertRefused("not in order", 0, 0, authors = listOf(b, a)) },
        { assertRefused("not in order", 0, 0, authors = listOf(a, a)) },
        { assertEquals(1, Json.decodeFromString(rgaOps, op(listOf(a), 1, 1, 1, 1, 1)).let { (it as RgaOp.Compact).positions.size }, "control") },
    )

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun rga(lamport: Long, author: ReplicaId, seq: Long) = RgaId(lamport, author, seq)
    private fun fugue(lamport: Long, author: ReplicaId, seq: Long) = FugueId(lamport, author, seq)
    private fun left(parent: FugueId) = FuguePlace(parent, FugueSide.Left, rightOrigin = null)
    private fun right(parent: FugueId, rightOrigin: FugueId? = null) = FuguePlace(parent, FugueSide.Right, rightOrigin)

    private fun assertRga(authors: String, numbers: String, places: Map<RgaId, RgaId>) =
        assertJson("""{"t":3,"pl":{"by":$authors,"at":[$numbers]}}""", rgaOps, RgaOp.Compact(places))

    private fun assertFugue(authors: String, numbers: String, places: Map<FugueId, FuguePlace>) =
        assertJson("""{"t":3,"pl":{"by":$authors,"at":[$numbers]}}""", fugueOps, FugueOp.Compact(places))

    private fun <Op> assertJson(expected: String, serializer: KSerializer<Op>, op: Op) {
        assertEquals(expected.replace(" ", ""), Json.encodeToString(serializer, op))
        assertEquals(op, Json.decodeFromString(serializer, expected))
    }

    private fun <S> assertBytes(expected: String, serializer: KSerializer<S>, state: S) {
        assertEquals(expected, Cbor.encodeToByteArray(serializer, state).toHexString())
        assertEquals(state, Cbor.decodeFromByteArray(serializer, expected.hexToByteArray()))
    }

    private fun packed(op: FugueOp.Compact): PackedPlaces =
        Cbor.decodeFromByteArray(PackedPlaces.serializer(), Cbor.encodeToByteArray(FuguePlacesSerializer, op.positions))

    /** Ids whose numbers are small or far apart, with two that differ in one number alone here and there. */
    private fun anyIds(random: Random): List<Triple<Long, ReplicaId, Long>> = List(random.nextInt(1, 30)) {
        val lamport = if (random.nextInt(10) == 0) random.nextLong() else random.nextLong(1, 12)
        val seq = if (random.nextInt(10) == 0) random.nextLong(1, Long.MAX_VALUE) else random.nextLong(1, 12)
        Triple(lamport, listOf(a, b, ReplicaId("")).random(random), seq)
    }.distinct()

    private fun <Id : Comparable<Id>, P> List<Id>.withAnyPlace(random: Random, head: Id, place: (Id) -> P): Map<Id, P> {
        val inOrder = sorted()
        return shuffled(random).associateWith { id -> place((inOrder.takeWhile { it < id }.takeLast(3) + head).random(random)) }
    }

    private fun <Id, P> assertRoundTrip(message: String, serializer: KSerializer<Map<Id, P>>, places: Map<Id, P>) {
        val bytes = Cbor.encodeToByteArray(serializer, places)
        val shuffled = places.entries.reversed().associate { it.key to it.value }
        assertEquals(places, Cbor.decodeFromByteArray(serializer, bytes), message)
        assertTrue(bytes.contentEquals(Cbor.encodeToByteArray(serializer, shuffled)), "$message: other bytes in another order")
    }

    private fun op(authors: List<ReplicaId>, vararg numbers: Long): String =
        """{"t":3,"pl":{"by":[${authors.joinToString { "\"${it.value}\"" }}],"at":[${numbers.joinToString()}]}}"""

    private fun assertRefused(why: String, vararg numbers: Long, authors: List<ReplicaId> = listOf(a)) {
        val refusal = assertFailsWith<SerializationException>(why) { Json.decodeFromString(rgaOps, op(authors, *numbers)) }
        assertContains(refusal.message.orEmpty(), why)
    }

    private companion object {
        // wire vectors: a compacted list
        const val RGA_COMPACTED =
            "bf636f70739fbf617400626964bf676c616d706f727403697265706c696361496463626f626373657101ff6176617a6161bf" +
                "676c616d706f727402697265706c696361496465616c6963656373657102ffffbf61740362706cbf6262799f65616c696365" +
                "ff6261749f010101020101ffffffff6e636f6d70616374656442656c6f77bfffff"
        const val FUGUE_COMPACTED =
            "bf636f70739fbf61740362706cbf6262799f65616c696365ff6261749f01010105010100ffffffbf617400626964bf676c61" +
                "6d706f727403697265706c696361496463626f626373657101ff6176617a6170bf676c616d706f727402697265706c696361" +
                "496465616c6963656373657102ff6173655269676874ffffff"

        // not wire vectors: from before the floor
        private const val HEAD = """{"lamport":-9223372036854775808,"replicaId":"","seq":0}"""
        private fun id(n: Int) = """{"lamport":$n,"replicaId":"alice","seq":$n}"""

        /** Written by hand after `RgaOpSerializer` of v0.7.9. JSON has no maps with such keys, so they are lists. */
        val OLD_RGA = """{"ops":[{"t":0,"id":${id(2)},"v":"2","a":$HEAD},{"t":0,"id":${id(4)},"v":"4","a":${id(3)}},""" +
            """{"t":2,"pos":[${id(1)},$HEAD]},{"t":2,"pos":[${id(3)},${id(1)}]}],"compactedBelow":{}}"""

        /** As a build before 0.8 wrote it. */
        const val OLD_FUGUE = "bf636f70739fbf61740263706f73bfbf676c616d706f727401697265706c696361496461616373657101ff" +
            "bf676c616d706f72743b7fffffffffffffff697265706c6963614964606373657100ffffffffff"
    }
}
