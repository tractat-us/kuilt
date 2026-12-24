package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How a [JsonNode.Leaf] write has to be built, measured on the scenario #4113 recorded.
 *
 * A leaf write is a new [MVRegister] handed to [JsonCrdt.set]. Built from the register the writer
 * just read, it supersedes exactly what the writer has seen, so a later write stays visible and
 * writing again resolves a conflict. Built from [MVRegister.empty], it mints the writer's first dot
 * `(W, 1)` every time. A peer that read the writer's earlier `(W, 1)` already counts that dot as
 * seen, so the fresh write is hidden — on every replica, the writer's own included — and it
 * supersedes nothing, so it cannot resolve a conflict either.
 *
 * Every scenario starts from the same place: W has written `"a"` and P has read it.
 */
class JsonCrdtLeafWriteTest {

    private val w = ReplicaId("W")
    private val p = ReplicaId("P")

    private val base = JsonCrdt.empty(w).piece { it.set(KEY, fresh(w, "a")) }

    @Test
    fun `a write from the register just read survives a concurrent write as a conflict`() {
        val fromW = base.piece { it.set(KEY, it.fromRead(w, "b")) }
        val fromP = base.withReplica(p).piece { it.set(KEY, it.fromRead(p, "p")) }

        assertAll(
            { assertEquals(setOf("a"), base.values()) },
            { assertEquals(setOf("b", "p"), fromW.piece(fromP).values()) },
            { assertEquals(setOf("b", "p"), fromP.piece(fromW).values()) },
        )
    }

    @Test
    fun `a write from the register just read stays visible after a peer rewrote the leaf`() {
        val rewritten = base.piece(base.withReplica(p).set(KEY, base.fromRead(p, "p")))
        val again = rewritten.piece { it.set(KEY, it.fromRead(w, "b")) }

        assertAll(
            { assertEquals(setOf("p"), rewritten.values()) },
            { assertEquals(setOf("b"), again.values()) },
        )
    }

    @Test
    fun `writing again from the register just read resolves a conflict`() {
        val conflict = conflictOnBothPeers()
        val resolved = conflict.piece { it.set(KEY, it.fromRead(w, "Resolved")) }
        val onP = conflict.withReplica(p).piece(resolved)

        assertAll(
            { assertEquals(setOf("Draft", "Final"), conflict.values()) },
            { assertEquals(setOf("Resolved"), resolved.values()) },
            { assertEquals(setOf("Resolved"), onP.values()) },
        )
    }

    /**
     * **Known limitation, pinned until JsonCrdt v2 (#3126 d).** The type accepts any register, so a
     * leaf built from [MVRegister.empty] still compiles and still converges — on the wrong value.
     * These are #4113's four rows. When the type derives the register itself this test goes red;
     * flip its expectations to the ones the test above asserts and keep it.
     */
    @Test
    fun `known limitation — a leaf from an empty register is hidden behind a peer that read the writer`() {
        // Row 1. W writes "b" fresh while P rewrites from what it read; both saw "a".
        val fromW = base.piece { it.set(KEY, fresh(w, "b")) }
        val fromP = base.withReplica(p).piece { it.set(KEY, it.fromRead(p, "p")) }
        val row1 = fromW.piece(fromP)
        // Row 2. W reads [p] and writes "b" fresh: its own write is invisible to itself.
        val row2 = row1.piece { it.set(KEY, fresh(w, "b")) }
        // Row 3. Writing fresh again does not heal while P's contribution stands.
        val row3 = row2.piece { it.set(KEY, fresh(w, "c")) }
        // Row 4. Writing from the register just read heals at once.
        val row4 = row3.piece { it.set(KEY, it.fromRead(w, "d")) }

        assertAll(
            { assertEquals(setOf("p"), row1.values(), "correct multi-value is [b, p]") },
            { assertEquals(row1, fromP.piece(fromW), "the wrong value still converges") },
            { assertEquals(setOf("p"), row2.values(), "correct is [b]") },
            { assertEquals(setOf("p"), row3.values(), "correct is [c]") },
            { assertEquals(setOf("d"), row4.values()) },
        )
    }

    /** The same limitation, on resolving a conflict: a fresh leaf supersedes only W's own value. */
    @Test
    fun `known limitation — a leaf from an empty register cannot resolve a conflict`() {
        val conflict = conflictOnBothPeers()
        val resolved = conflict.piece { it.set(KEY, fresh(w, "Resolved")) }

        assertAll(
            { assertEquals(setOf("Draft", "Final"), conflict.values()) },
            { assertEquals(setOf("Final", "Resolved"), resolved.values(), "correct is [Resolved]") },
        )
    }

    /**
     * The one gap the read-then-write pattern leaves: after a remove the key has no register to
     * read, so the re-add starts from an empty one and mints `(W, 1)` again. Same pin as above.
     */
    @Test
    fun `known limitation — the first write after a remove and re-add can be hidden and the next heals it`() {
        val readded = base.piece { it.remove(KEY) }.piece { it.set(KEY, it.fromRead(w, "b")) }
        val fromP = base.withReplica(p).piece { it.set(KEY, it.fromRead(p, "p")) }
        val merged = readded.piece(fromP)
        val healed = merged.piece { it.set(KEY, it.fromRead(w, "c")) }

        assertAll(
            { assertEquals(setOf("b"), readded.values()) },
            { assertEquals(setOf("p"), merged.values(), "correct multi-value is [b, p]") },
            { assertEquals(merged, fromP.piece(readded)) },
            { assertEquals(setOf("c"), healed.values()) },
        )
    }

    /** W writes "Draft" and P concurrently writes "Final", each from the register it read. */
    private fun conflictOnBothPeers(): JsonCrdt {
        val start = JsonCrdt.empty(w)
        val draft = start.piece { it.set(KEY, it.fromRead(w, "Draft")) }
        val final = start.withReplica(p).piece { it.set(KEY, it.fromRead(p, "Final")) }
        return draft.piece(final)
    }

    private fun fresh(writer: ReplicaId, value: String) =
        JsonNode.Leaf(MVRegister.empty<JsonValue>().set(writer, JsonValue.Str(value)))

    private fun JsonCrdt.fromRead(writer: ReplicaId, value: String): JsonNode.Leaf {
        val current = (this[KEY] as? JsonNode.Leaf)?.register ?: MVRegister.empty()
        return JsonNode.Leaf(current.set(writer, JsonValue.Str(value)))
    }

    private fun JsonCrdt.values(): Set<String> =
        (this[KEY] as JsonNode.Leaf).register.values.map { (it as JsonValue.Str).value }.toSet()

    private companion object {
        const val KEY = "title"
    }
}
