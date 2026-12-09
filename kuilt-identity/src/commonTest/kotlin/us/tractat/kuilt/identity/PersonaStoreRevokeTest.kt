@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [PersonaStore.revoke] (#4293): a device of the persona revokes another of its keys, and the store
 * keeps the revocation before it returns, as [PersonaStore.endorse] keeps an endorsement.
 *
 * The world is a phone that minted the persona and endorsed a tablet, the lost device, and a laptop
 * at the rank each test picks. The laptop adopts the persona on its own store, and revokes from there.
 */
class PersonaStoreRevokeTest {
    private val scheme = FakeKeyScheme(Random(4293))

    private fun keysOver(): DeviceKeyStore =
        InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }

    private class World(
        val laptopKeys: DeviceKeyStore,
        val laptopDurable: InMemoryDurableStore,
        val laptop: PersonaStore,
        val persona: StoredPersona,
        val tablet: DidKey,
    )

    private suspend fun world(laptopRank: DeviceRank): World {
        val phoneKeys = keysOver()
        val phone = PersonaStore.open(InMemoryDurableStore(), phoneKeys, scheme)
        val p = phone.mint(Random(1))
        val tablet = keysOver().newPersonaKey()
        val laptopKeys = keysOver()
        val laptopKey = laptopKeys.newPersonaKey()
        assertIs<PersonaWrite.Written<*>>(phone.endorse(p.id, p.key, tablet.id, tablet.sealingKey, DeviceRank.Trusted), "rig: the phone endorses the tablet")
        assertIs<PersonaWrite.Written<*>>(phone.endorse(p.id, p.key, laptopKey.id, laptopKey.sealingKey, laptopRank), "rig: the phone endorses the laptop")
        val laptopDurable = InMemoryDurableStore()
        val laptop = PersonaStore.open(laptopDurable, laptopKeys, scheme)
        val held = assertNotNull(laptop.adopt(laptopKey, assertNotNull(phone.graph(p.id))), "rig: the laptop adopts the persona")
        return World(laptopKeys, laptopDurable, laptop, held, tablet.id)
    }

    /** A trusted device revokes a lost one: the store keeps the revocation, so the tablet no longer speaks for the persona here. */
    @Test
    fun aTrustedDeviceRevokesALostOne() = runTest {
        val w = world(DeviceRank.Trusted)
        val tabletBefore = assertNotNull(w.laptop.graph(w.persona.id)).isValid(w.tablet)

        val written = assertIs<PersonaWrite.Written<Revocation>>(w.laptop.revoke(w.persona.id, w.persona.key, w.tablet))

        val after = assertNotNull(w.laptop.graph(w.persona.id))
        val headAfter = w.persona.key.lastSigned()
        assertAll(
            { assertTrue(tabletBefore, "rig: the tablet speaks for the persona before") },
            { assertEquals(w.tablet, written.statement.key, "the revocation names the tablet") },
            { assertContentEquals(written.statement.wire, headAfter, "the laptop's key holds it as its head") },
            { assertTrue(after.statements.any { it.hash == written.statement.hash }, "the store keeps the revocation") },
            { assertFalse(after.isValid(w.tablet), "so the tablet no longer speaks for the persona") },
            { assertTrue(after.isValid(w.persona.key.id), "and the laptop still does") },
        )
    }

    /**
     * An ordinary device has no authority to revoke: refused, with nothing signed and nothing kept,
     * here or after a reopen. The control is the same world with the laptop trusted, where the same
     * call signs and the store keeps it, so the refusal is the rank's.
     */
    @Test
    fun aDeviceWithoutAuthorityIsRefusedAndNothingIsKept() = runTest {
        suspend fun arm(rank: DeviceRank): List<() -> Unit> {
            val w = world(rank)
            val head = w.persona.key.lastSigned()
            val before = assertNotNull(w.laptop.graph(w.persona.id)).statements.map { it.hash }
            val write = w.laptop.revoke(w.persona.id, w.persona.key, w.tablet)
            val after = assertNotNull(w.laptop.graph(w.persona.id))
            val reopened = assertNotNull(PersonaStore.open(w.laptopDurable, w.laptopKeys, scheme).graph(w.persona.id))
            val headAfter = w.persona.key.lastSigned()
            return if (rank == DeviceRank.Ordinary) {
                listOf(
                    { assertIs<PersonaWrite.Refused>(write, "an ordinary device's revocation: $write") },
                    { assertContentEquals(head, headAfter, "the ordinary device's key signed nothing") },
                    { assertEquals(before, after.statements.map { it.hash }, "the store kept nothing") },
                    { assertEquals(before, reopened.statements.map { it.hash }, "nor does a reopen find anything") },
                    { assertTrue(after.isValid(w.tablet), "the tablet still speaks for the persona") },
                )
            } else {
                listOf(
                    { assertIs<PersonaWrite.Written<*>>(write, "control, a trusted laptop: the same call signs") },
                    { assertTrue(after.statements.size > before.size, "control: and the store keeps it") },
                    { assertFalse(after.isValid(w.tablet), "control: so the tablet is revoked") },
                )
            }
        }
        assertAll(*(arm(DeviceRank.Ordinary) + arm(DeviceRank.Trusted)).toTypedArray())
    }

    /**
     * The revocation is in the store's own write, so a reopen still holds the tablet revoked.
     *
     * The phone's store revokes with the laptop's key, which it does not hold: a reopen merges the
     * last statement of each key the store holds, and that alone would restore a revocation signed by
     * the store's own key whether or not the store kept it. Here only the store's write can carry it.
     */
    @Test
    fun aRevocationSurvivesAReopen() = runTest {
        val phoneKeys = keysOver()
        val phoneDurable = InMemoryDurableStore()
        val phone = PersonaStore.open(phoneDurable, phoneKeys, scheme)
        val p = phone.mint(Random(1))
        val tablet = keysOver().newPersonaKey()
        val laptop = keysOver().newPersonaKey()
        assertIs<PersonaWrite.Written<*>>(phone.endorse(p.id, p.key, tablet.id, tablet.sealingKey, DeviceRank.Trusted), "rig: the phone endorses the tablet")
        assertIs<PersonaWrite.Written<*>>(phone.endorse(p.id, p.key, laptop.id, laptop.sealingKey, DeviceRank.Trusted), "rig: the phone endorses the laptop")

        val written = assertIs<PersonaWrite.Written<Revocation>>(phone.revoke(p.id, laptop, tablet.id))

        val reopened = assertNotNull(PersonaStore.open(phoneDurable, phoneKeys, scheme).graph(p.id))
        assertAll(
            { assertTrue(reopened.statements.any { it.hash == written.statement.hash }, "a reopen holds the revocation") },
            { assertFalse(reopened.isValid(tablet.id), "and the tablet stays revoked") },
            { assertTrue(reopened.isValid(laptop.id) && reopened.isValid(p.key.id), "and the laptop and phone still speak for the persona") },
        )
    }
}
