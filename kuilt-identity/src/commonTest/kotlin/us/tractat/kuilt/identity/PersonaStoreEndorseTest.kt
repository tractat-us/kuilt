@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakePersonaKeyStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [PersonaStore.endorse] and [PersonaStore.endorseAsRecovery] (#4105): the passkey guard reads the
 * store's own recovery index, so no caller can hand it the wrong one, and [PersonaStore.recordRecovery]
 * keeps an rpId only when the persona commits a passkey under it.
 *
 * Each persona commits one recovery passkey over the secret of K, a key a device may also hold, under
 * "a.example" ([holdPasskeyPersona]).
 */
class PersonaStoreEndorseTest {
    private val scheme = FakeKeyScheme(Random(41050))
    private val keys = fakePersonaKeyStore(scheme)

    private suspend fun open(): PersonaStore = PersonaStore.open(InMemoryDurableStore(), keys, scheme)

    private fun refusedAsPasskey(write: PersonaWrite<*>): Boolean = (write as? PersonaWrite.Refused)?.reason.orEmpty().contains("passkey")

    /**
     * The type-shaped property: an endorsement of a recorded passkey's key is refused, and no caller
     * passed an index. Both writers refuse it, a device and the passkey itself as a recovery method,
     * and nothing is signed or kept. The control is the same store with nothing recorded, where the
     * same write signs and is kept, so the refusal is the record's.
     */
    @Test
    fun theStoreRefusesToEndorseARecordedPasskeysKey() = runTest {
        suspend fun arm(recorded: Boolean): List<() -> Unit> {
            val store = open()
            val k = keys.newPersonaKey()
            val p = store.holdPasskeyPersona(keys, k.id, listOf("a.example"), scheme)
            if (recorded) store.recordRecovery(p.id, RecordedRecovery.Passkey(k.id, "a.example", byteArrayOf(1)))
            val head = p.key.lastSigned()
            val graph = store.graph(p.id)?.statements?.map { it.hash }
            val asDevice = store.endorse(p.id, p.key, k.id, k.sealingKey, DeviceRank.Trusted)
            val headAfterDevice = p.key.lastSigned()
            val after = store.graph(p.id)
            return if (recorded) {
                // Only where the device was refused: after a signed endorsement of K, the passkey's
                // own statement would be a reveal, and the control would read that instead.
                val asMethod = store.endorseAsRecovery(p.id, FakePasskey(k, "a.example"), k.id, k.sealingKey, DeviceRank.Trusted)
                listOf(
                    { assertTrue(refusedAsPasskey(asDevice), "a device's endorsement of K: $asDevice") },
                    { assertTrue(refusedAsPasskey(asMethod), "the passkey's own endorsement of K: $asMethod") },
                    { assertContentEquals(head, headAfterDevice, "the device key signed nothing") },
                    { assertEquals(graph, store.graph(p.id)?.statements?.map { it.hash }, "and the store kept nothing") },
                )
            } else {
                listOf(
                    { assertIs<PersonaWrite.Written<*>>(asDevice, "control, nothing recorded: the device signs") },
                    { assertTrue(after?.isValid(k.id) == true, "control: and the store keeps it, so K is a device") },
                )
            }
        }
        assertAll(*(arm(recorded = true) + arm(recorded = false)).toTypedArray())
    }

    /**
     * An rpId is checked against the commitment, which this device can test because it holds the
     * salt: a wrong case, another rpId, or a key the persona commits no passkey over is refused with
     * [PasskeyNotCommittedException], and the index is left as it was. The control records the
     * committed rpId, and a method with no rpId is not checked.
     */
    @Test
    fun recordRecoveryRefusesAnRpIdThePersonaDoesNotCommit() = runTest {
        val store = open()
        val k = keys.newPersonaKey()
        val other = keys.newPersonaKey().id
        val p = store.holdPasskeyPersona(keys, k.id, listOf("a.example"), scheme, p256 = listOf(other))
        val refusals = listOf(
            assertFailsWith<PasskeyNotCommittedException>("another case") { store.recordRecovery(p.id, RecordedRecovery.Passkey(k.id, "A.example", null)) },
            assertFailsWith<PasskeyNotCommittedException>("another rpId") { store.recordRecovery(p.id, RecordedRecovery.Passkey(k.id, "b.example", null)) },
            assertFailsWith<PasskeyNotCommittedException>("another key") { store.recordRecovery(p.id, RecordedRecovery.Passkey(other, "a.example", null)) },
        )
        val afterRefusals = store.recoveryMethods(p.id)
        store.recordRecovery(p.id, RecordedRecovery.Passkey(k.id, "a.example", null))
        store.recordRecovery(p.id, RecordedRecovery.P256(other))
        assertAll(
            { assertEquals(listOf("A.example", "b.example", "a.example"), refusals.map { it.rpId }) },
            { assertEquals(emptyList(), afterRefusals, "a refused record keeps nothing") },
            { assertEquals(setOf(k.id to "a.example", other to null), store.recoveryMethods(p.id).map { it.method to (it as? RecordedRecovery.Passkey)?.rpId }.toSet(), "control") },
        )
    }

    /**
     * A record made after the endorsement of its key signed does not undo the endorsement, and the
     * guard refuses only from then on: the limit the spec's *The guard* paragraph states.
     */
    @Test
    fun aRecordAfterTheEndorsementGuardsOnlyFromThen() = runTest {
        val store = open()
        val k = keys.newPersonaKey()
        val d = keys.newPersonaKey()
        val p = store.holdPasskeyPersona(keys, k.id, listOf("a.example"), scheme)
        val first = store.endorse(p.id, p.key, k.id, k.sealingKey, DeviceRank.Trusted)
        store.recordRecovery(p.id, RecordedRecovery.Passkey(k.id, "a.example", null))
        val again = store.endorse(p.id, p.key, k.id, k.sealingKey, DeviceRank.Ordinary)
        val unrelated = store.endorse(p.id, p.key, d.id, d.sealingKey, DeviceRank.Trusted)
        assertAll(
            { assertIs<PersonaWrite.Written<*>>(first, "the rig: nothing was recorded, so it signed") },
            { assertTrue(store.graph(p.id)?.isValid(k.id) == true, "the signed endorsement stands") },
            { assertTrue(refusedAsPasskey(again), "from the record on, K is refused: $again") },
            { assertIs<PersonaWrite.Written<*>>(unrelated, "control: another key still signs") },
        )
    }
}
