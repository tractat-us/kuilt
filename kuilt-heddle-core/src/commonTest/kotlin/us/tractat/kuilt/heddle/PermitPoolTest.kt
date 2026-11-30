package us.tractat.kuilt.heddle

import kotlinx.serialization.json.Json
import us.tractat.kuilt.crdt.ReplicaId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import us.tractat.kuilt.test.assertAll

class PermitPoolTest {

    private val a = ReplicaId("a")
    private val b = ReplicaId("b")
    private val c = ReplicaId("c")

    private fun PermitPool.with(patch: us.tractat.kuilt.crdt.Patch<PermitPool>?): PermitPool =
        piece(assertNotNull(patch, "the mutator refused").delta)

    @Test
    fun aPermitInUseIsNotFree() {
        val pool = PermitPool.granted(mapOf(a to 2L))
        assertAll(
            { assertTrue(pool.hasFree(a, inUse = 1L)) },
            { assertFalse(pool.hasFree(a, inUse = 2L)) },
            { assertNull(pool.lend(a, b, amount = 2L, inUse = 1L), "lent a permit in use") },
            { assertNull(pool.burn(a, amount = 2L, inUse = 1L), "burned a permit in use") },
            { assertNotNull(pool.lend(a, b, amount = 1L, inUse = 1L)) },
        )
    }

    @Test
    fun aLendMovesPermitsAndConservesTheCeiling() {
        val pool = PermitPool.granted(mapOf(a to 3L, b to 1L)).with(PermitPool.granted(mapOf(a to 3L)).lend(a, b, 2L, 0L))
        assertAll(
            { assertEquals(1L, pool.allowance(a)) },
            { assertEquals(3L, pool.allowance(b)) },
            { assertEquals(0L, pool.allowance(c)) },
            { assertEquals(4L, pool.inForce) },
        )
    }

    @Test
    fun aBurnLowersTheCeilingInForce() {
        val granted = PermitPool.granted(mapOf(a to 3L, b to 1L))
        val pool = granted.with(granted.burn(a, 2L, inUse = 1L))
        assertAll(
            { assertEquals(1L, pool.allowance(a)) },
            { assertEquals(2L, pool.inForce) },
            { assertNull(pool.burn(a, 1L, inUse = 1L)) },
        )
    }

    @Test
    fun aGrantIsAnAbsoluteTotalSoReapplyingItAddsNothing() {
        val first = PermitPool.granted(mapOf(a to 2L, b to 1L))
        val raised = first.piece(PermitPool.granted(mapOf(a to 3L, b to 1L)))
        assertAll(
            { assertEquals(4L, raised.inForce) },
            { assertEquals(raised, raised.piece(PermitPool.granted(mapOf(a to 3L, b to 1L)))) },
            { assertEquals(raised, raised.piece(first)) },
        )
    }

    @Test
    fun aZeroGrantIsNoGrant() {
        assertEquals(PermitPool.EMPTY, PermitPool.granted(mapOf(a to 0L)))
    }

    @Test
    fun invalidArgumentsAreRefused() {
        val pool = PermitPool.granted(mapOf(a to 2L))
        assertAll(
            { assertFailsWith<IllegalArgumentException> { PermitPool.granted(mapOf(a to -1L)) } },
            { assertFailsWith<IllegalArgumentException> { pool.lend(a, a, 1L, 0L) } },
            { assertFailsWith<IllegalArgumentException> { pool.lend(a, b, 0L, 0L) } },
            { assertFailsWith<IllegalArgumentException> { pool.burn(a, 0L, 0L) } },
            { assertFailsWith<IllegalArgumentException> { pool.hasFree(a, inUse = -1L) } },
        )
    }

    /**
     * A `Quilter` hashes the encoding for its anti-entropy root, so two peers that merged in
     * different orders must encode the same bytes. `lent` is the field built through a `HashMap`
     * by the join, so the two orders here insert its rows in opposite orders.
     */
    @Test
    fun equalPoolsEncodeToEqualBytesWhateverTheMergeOrder() {
        val granted = PermitPool.granted(mapOf(a to 5L, b to 5L, c to 5L))
        val fromC = assertNotNull(granted.lend(c, a, 1L, 0L)).delta
        val fromA = assertNotNull(granted.lend(a, b, 2L, 0L)).delta
        val fromB = assertNotNull(granted.lend(b, c, 3L, 0L)).delta
        val one = granted.piece(fromC).piece(fromA).piece(fromB)
        val other = granted.piece(fromB).piece(fromA).piece(fromC)
        val encodedOne = Json.encodeToString(PermitPool.serializer(), one)
        assertAll(
            { assertEquals(one, other) },
            { assertEquals(encodedOne, Json.encodeToString(PermitPool.serializer(), other)) },
            { assertEquals(one, Json.decodeFromString(PermitPool.serializer(), encodedOne)) },
        )
    }

    @Test
    fun aDecodedSelfLendIsRefused() {
        val granted = PermitPool.granted(mapOf(a to 5L))
        val encoded = Json.encodeToString(PermitPool.serializer(), granted.with(granted.lend(a, b, 1L, 0L)))
        val forged = encoded.replace("\"lent\":{\"a\":{\"counts\":{\"b\"", "\"lent\":{\"a\":{\"counts\":{\"a\"")
        check(forged != encoded) { "the forgery did not apply to $encoded" }
        assertFailsWith<IllegalArgumentException> { Json.decodeFromString(PermitPool.serializer(), forged) }
    }
}
