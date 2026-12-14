package us.tractat.kuilt.heddle

import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every field of the snapshot has its arm in a delta (#4162 review). [DeltaFormat1] and its parts
 * list their arms by hand, so a field added to [SnapshotFormat1], [LedgerFormat1] or
 * [AllocatorMemory] with a default compiles straight through [LocalHeddleDelta.applyTo], which then
 * keeps the full copy's value: a replay resets it, and the property test cannot see a field its
 * generator never moves. So the arms are held to the fields by their serial names, in order.
 *
 * Exempt, and only these: the ledger's `parents`, which format 1 always writes empty; and the
 * delta's own `base`, which names its full copy. The leases are one arm of another shape, a list
 * put and a list removed, under the same name.
 *
 * Why names and not a type: the arms are separate types on purpose, each a frozen surrogate, and
 * nothing in the type system ties one class's fields to another's. A descriptor is what both
 * serializers already expose, so the comparison costs no reflection and runs on every target.
 */
class LocalHeddleDeltaShapeTest {

    @Test
    fun everySnapshotFieldHasItsDeltaArm() {
        assertAll(
            { assertEquals(listOf<String>(), missingArms(SnapshotFormat1.serializer().descriptor, DeltaFormat1.serializer().descriptor, exempt = setOf("base"))) },
            { assertEquals(listOf<String>(), missingArms(LedgerFormat1.serializer().descriptor, LedgerDeltaFormat1.serializer().descriptor, exempt = setOf("parents"))) },
            { assertEquals(listOf<String>(), missingArms(AllocatorMemory.serializer().descriptor, MemoryDeltaFormat1.serializer().descriptor, exempt = emptySet())) },
        )
    }

    /**
     * The positive control, committed so it runs on every build: a memory with one field more than
     * [AllocatorMemory], `newClock`, defaulted as a new field must be, against the real
     * [MemoryDeltaFormat1]. The check names it.
     */
    @Test
    fun aFieldWithNoDeltaArmIsNamed() {
        assertEquals(
            listOf("snapshot has newClock, delta has no arm for it"),
            missingArms(MemoryWithANewField.serializer().descriptor, MemoryDeltaFormat1.serializer().descriptor, exempt = emptySet()),
        )
    }

    /**
     * Each way the two lists of names part, as a message: a field with no arm, an arm with no field,
     * or both present in another order. Empty when the arms match the fields one for one, in order,
     * once [exempt] is set aside from both.
     */
    private fun missingArms(snapshot: SerialDescriptor, delta: SerialDescriptor, exempt: Set<String>): List<String> {
        val fields = names(snapshot) - exempt
        val arms = names(delta) - exempt
        val problems = (fields - arms.toSet()).map { "snapshot has $it, delta has no arm for it" } +
            (arms - fields.toSet()).map { "delta has $it, snapshot has no such field" }
        return problems.ifEmpty { if (fields != arms) listOf("arms $arms are not in the fields' order $fields") else emptyList() }
    }

    private fun names(descriptor: SerialDescriptor): List<String> = (0 until descriptor.elementsCount).map(descriptor::getElementName)

    /** [AllocatorMemory]'s fields in its wire order, and one more. */
    @Serializable
    private class MemoryWithANewField(
        val wakeOffsets: Map<String, Long> = emptyMap(),
        val demandingObserved: Map<String, Boolean> = emptyMap(),
        val clocks: Map<String, Long> = emptyMap(),
        val served: Map<String, Long> = emptyMap(),
        val departures: Map<String, Long> = emptyMap(),
        val shiftRemainders: Map<String, Long> = emptyMap(),
        val newClock: Map<String, Long> = emptyMap(),
    )
}
