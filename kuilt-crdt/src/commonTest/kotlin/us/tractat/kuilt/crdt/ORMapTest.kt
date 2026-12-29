package us.tractat.kuilt.crdt

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ORMapTest {

    private val a = ReplicaId("A")
    private val b = ReplicaId("B")

    @Test
    fun emptyMap() {
        assertNull(ORMap.empty<String, GSet<String>>()["nope"])
        assertEquals(emptySet<String>(), ORMap.empty<String, GSet<String>>().keys)
    }

    @Test
    fun putThenContains() {
        val m = ORMap.empty<String, GSet<String>>().piece { it.put(a, "votes", GSet.of("ann")) }
        assertTrue("votes" in m.keys)
        assertEquals(GSet.of("ann"), m["votes"])
    }

    @Test
    fun valuesMergeViaTheirOwnPiece() {
        // Alice and Bob each put a voter under "votes"; merge keeps both.
        val mA = ORMap.empty<String, GSet<String>>().piece { it.put(a, "votes", GSet.of("ann")) }
        val mB = ORMap.empty<String, GSet<String>>().piece { it.put(b, "votes", GSet.of("bob")) }
        val merged = mA.piece(mB)
        assertEquals(GSet.of("ann", "bob"), merged["votes"])
    }

    @Test
    fun aReplicasSecondPutKeepsItsFirst() {
        // A put is additive over the value lattice, including across the putter's *own* writes. The
        // second put supersedes the first's tag, so the fresh tag has to carry what that tag held —
        // drop that fold and a replica silently loses its own history on every re-put.
        val m = ORMap.empty<String, GSet<String>>()
            .piece { it.put(a, "votes", GSet.of("ann")) }
            .piece { it.put(a, "votes", GSet.of("bob")) }

        assertEquals(GSet.of("ann", "bob"), m["votes"])
        assertEquals(1, m.tagsOn("votes").size, "…while still leaving the replica one tag on the key")
    }

    @Test
    fun removeMakesKeyAbsent() {
        val m = ORMap.empty<String, GSet<String>>().piece { it.put(a, "votes", GSet.of("ann")) }
        assertFalse("votes" in m.piece { it.remove("votes") }.keys)
        assertNull(m.piece { it.remove("votes") }["votes"])
    }

    @Test
    fun addWinsOverConcurrentRemove() {
        // shared start: alice puts "votes" -> {ann}
        val start = ORMap.empty<String, GSet<String>>().piece { it.put(a, "votes", GSet.of("ann")) }
        val alice = start.piece { it.remove("votes") }            // alice removes what she saw
        val bob = start.piece { it.put(b, "votes", GSet.of("bob")) } // bob concurrently re-puts
        val merged = alice.piece(bob)
        assertTrue("votes" in merged.keys) // add wins: bob's presence tag (B,1) survives
        // …and the value is bob's contribution alone. Alice's remove retired tag (A,1), and a tag
        // takes the write made under it — so {ann} goes with it, while bob's concurrent {bob},
        // whose tag she never saw, stays. Before #2086 this read both: bob's put folded {ann} into a
        // single entry-level value that alice's remove could no longer reach, which is exactly the
        // blend that made `piece` non-associative.
        assertEquals(GSet.of("bob"), merged["votes"])
    }

    @Test
    fun aRemoveTakesTheWholeFoldSittingOnTheTagItRetires() {
        // The same shape one step on: the key is put twice before the remove, so the tag the
        // remover retires is carrying a fold of two writes rather than one, and both go.
        val start = ORMap.empty<String, GSet<String>>()
            .piece { it.put(a, "votes", GSet.of("ann")) }
            .piece { it.put(a, "votes", GSet.of("cat")) }
        val bob = start.piece { it.put(b, "votes", GSet.of("bob")) }
        val merged = start.piece { it.remove("votes") }.piece(bob)

        assertEquals(GSet.of("bob"), merged["votes"], "only the write the remover never observed survives")
    }

    /**
     * **The boundary on "a remove takes the writes it observed".** It is true of the writes still
     * sitting on the tags the remover retired — and a re-put by their author moves them off those
     * tags first.
     *
     * `A` writes `{ann}` under tag `(A,1)`. `B` syncs and sees it. Concurrently `A` re-puts, which
     * supersedes `(A,1)` and re-homes its write onto the fresh `(A,2)`, while `B` removes the key —
     * retiring `(A,1)`, the only tag it knows. The merge keeps `{ann}`: it is riding a tag `B` never
     * saw, so `B`'s removal does not reach it.
     *
     * This is a deliberate consequence of a put being additive over the value lattice while leaving
     * a replica one tag per key, not a hole in the observed-remove rule — associativity holds
     * throughout, because a tag's payload is fixed when the tag is minted rather than blended at
     * join time. It is pinned because it is the semantic edge a consumer eventually meets, and an
     * unpinned documented boundary rots.
     */
    @Test
    fun aReplicasRePutCarriesItsEarlierWriteBeyondAConcurrentRemove() {
        val start = ORMap.empty<String, GSet<String>>().piece { it.put(a, "votes", GSet.of("ann")) }
        val alice = start.piece { it.put(a, "votes", GSet.of("bob")) } // supersedes (A,1), re-homes {ann}
        val bob = start.piece { it.remove("votes") }                         // retires (A,1) — all bob can see

        val merged = alice.piece(bob)

        assertAll(
            { assertEquals(GSet.of("ann", "bob"), merged["votes"], "the re-homed write outlives a remove of its original tag") },
            {
                assertEquals(
                    merged,
                    bob.piece(alice),
                    "…and it does so in either order — this is a semantics boundary, not a race",
                )
            },
        )
    }

    @Test
    fun mergeIsCommutative() {
        val start = ORMap.empty<String, GSet<String>>().piece { it.put(a, "votes", GSet.of("ann")) }
        val alice = start.piece { it.remove("votes") }
        val bob = start.piece { it.put(b, "votes", GSet.of("bob")) }
        assertEquals(alice.piece(bob), bob.piece(alice))
    }

    @Test
    fun roundTripsThroughJson() {
        // An entry keys its contributions by Dot, so plain JSON needs the structured-key flag —
        // same as MVRegister and ResettableCounter. CBOR and Protobuf need nothing.
        val json = Json { allowStructuredMapKeys = true }
        val m = ORMap.empty<String, GSet<String>>().piece { it.put(a, "votes", GSet.of("ann")) }
        val ser = ORMap.serializer(String.serializer(), GSet.serializer(String.serializer()))
        assertEquals(m, json.decodeFromString(ser, json.encodeToString(ser, m)))
    }
}
