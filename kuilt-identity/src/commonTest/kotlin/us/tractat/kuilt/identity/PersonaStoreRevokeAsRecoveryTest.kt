@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [PersonaStore.revokeAsRecovery] (#4311): the persona's recovery method revokes one of its keys,
 * and the store keeps the revocation before it returns, as [PersonaStore.endorseAsRecovery] keeps an
 * endorsement. How a persona that has lost its only trusted device removes it.
 *
 * The world is a phone that minted the persona committing one recovery method, a written-down
 * P-256 key, and endorsed a tablet, the lost device. The method's key is never in the phone's key
 * store: a recovery method is not a device, and keeps no head the store could re-merge on [PersonaStore.open].
 */
class PersonaStoreRevokeAsRecoveryTest {
    private val scheme = FakeKeyScheme(Random(4311))

    private fun keysOver(): DeviceKeyStore =
        InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }

    private class World(
        val keys: DeviceKeyStore,
        val durable: InMemoryDurableStore,
        val store: PersonaStore,
        val persona: StoredPersona,
        val method: StatementSigner,
        val tablet: DidKey,
    )

    private suspend fun world(): World {
        val keys = keysOver()
        val durable = InMemoryDurableStore()
        val store = PersonaStore.open(durable, keys, scheme)
        val method = scheme.generate()
        val p = store.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(method.id) }))
        val tablet = keysOver().newPersonaKey()
        assertIs<PersonaWrite.Written<*>>(store.endorse(p.id, p.key, tablet.id, tablet.sealingKey, DeviceRank.Trusted), "rig: the phone endorses the tablet")
        return World(keys, durable, store, p, method.asStatementSigner(), tablet.id)
    }

    /** The committed recovery method revokes the lost tablet: the store keeps the revocation, so the tablet no longer speaks for the persona here. */
    @Test
    fun aCommittedRecoveryMethodRevokes() = runTest {
        val w = world()
        val tabletBefore = assertNotNull(w.store.graph(w.persona.id)).isValid(w.tablet)

        val written = assertIs<PersonaWrite.Written<Revocation>>(w.store.revokeAsRecovery(w.persona.id, w.method, w.tablet))

        val after = assertNotNull(w.store.graph(w.persona.id))
        assertAll(
            { assertTrue(tabletBefore, "rig: the tablet speaks for the persona before") },
            { assertEquals(w.tablet, written.statement.key, "the revocation names the tablet") },
            { assertTrue(after.statements.any { it.hash == written.statement.hash }, "the store keeps the revocation") },
            { assertTrue(written.statement.hash in after.counted, "and it counts") },
            { assertFalse(after.isValid(w.tablet), "so the tablet no longer speaks for the persona") },
            { assertTrue(after.isValid(w.persona.key.id), "and the phone still does") },
        )
    }

    /**
     * A key the persona does not commit as a recovery method is refused, and nothing is kept, here
     * or after a reopen. The control is the same world signed by the committed method, where the
     * same call is written and kept, so the refusal is the commitment's.
     */
    @Test
    fun aKeyThatIsNotACommittedMethodIsRefusedAndNothingIsKept() = runTest {
        suspend fun arm(committed: Boolean): List<() -> Unit> {
            val w = world()
            val by = if (committed) w.method else scheme.generate().asStatementSigner()
            val before = assertNotNull(w.store.graph(w.persona.id)).statements.map { it.hash }
            val write = w.store.revokeAsRecovery(w.persona.id, by, w.tablet)
            val after = assertNotNull(w.store.graph(w.persona.id))
            val reopened = assertNotNull(PersonaStore.open(w.durable, w.keys, scheme).graph(w.persona.id))
            return if (!committed) {
                listOf(
                    { assertIs<PersonaWrite.Refused>(write, "an uncommitted key's revocation: $write") },
                    { assertEquals(before, after.statements.map { it.hash }, "the store kept nothing") },
                    { assertEquals(before, reopened.statements.map { it.hash }, "nor does a reopen find anything") },
                    { assertTrue(after.isValid(w.tablet), "the tablet still speaks for the persona") },
                )
            } else {
                listOf(
                    { assertIs<PersonaWrite.Written<*>>(write, "control, the committed method: the same call signs") },
                    { assertTrue(after.statements.size > before.size, "control: and the store keeps it") },
                    { assertFalse(after.isValid(w.tablet), "control: so the tablet is revoked") },
                )
            }
        }
        assertAll(*(arm(committed = false) + arm(committed = true)).toTypedArray())
    }

    /**
     * The revocation is in the store's own write, so a reopen still holds the tablet revoked.
     *
     * The method's key is one this store does not hold: a reopen merges the last statement of each
     * key the store holds, and that alone would restore a revocation signed by a held key whether or
     * not the store kept it. Here only the store's write can carry it.
     */
    @Test
    fun aRecoveryRevocationSurvivesAReopen() = runTest {
        val w = world()

        val written = assertIs<PersonaWrite.Written<Revocation>>(w.store.revokeAsRecovery(w.persona.id, w.method, w.tablet))

        val reopened = assertNotNull(PersonaStore.open(w.durable, w.keys, scheme).graph(w.persona.id))
        assertAll(
            { assertTrue(reopened.statements.any { it.hash == written.statement.hash }, "a reopen holds the revocation") },
            { assertFalse(reopened.isValid(w.tablet), "and the tablet stays revoked") },
            { assertTrue(reopened.isValid(w.persona.key.id), "and the phone still speaks for the persona") },
        )
    }
}
