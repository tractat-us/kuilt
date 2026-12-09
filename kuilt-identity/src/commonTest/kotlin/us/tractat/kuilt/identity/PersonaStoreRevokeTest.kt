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
import kotlin.test.assertFailsWith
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

    /** A pass [host] issues in its own name to [subject], valid everywhere it hosts and for good. */
    private suspend fun pass(host: DeviceKey, subject: GrantSubject): Grant =
        Grant.issue(host, GrantAuthority.Key(host.id), subject, GrantScope.AnyRoomOfIssuer, issuedAt = 1, notAfter = Grant.NO_EXPIRY)

    /**
     * The laptop holds passes from two hosts that let the persona in, one to the persona and one to
     * its key here, and a third host's pass to the laptop as itself. The revocation names the two
     * hosts and not the third, and erases no pass, unlike a retirement (#4294).
     */
    @Test
    fun aRevocationNamesEveryHostThatLetThePersonaInHere() = runTest {
        val w = world(DeviceRank.Trusted)
        val toPersona = scheme.generate()
        val toKey = scheme.generate()
        val toDevice = scheme.generate()
        w.laptopKeys.keepGrant(pass(toPersona, GrantSubject.Persona(w.persona.id)))
        w.laptopKeys.keepGrant(pass(toKey, GrantSubject.Key(w.persona.key.id)))
        w.laptopKeys.keepGrant(pass(toDevice, GrantSubject.Key(w.laptopKeys.deviceKey().id)))
        val held = w.laptopKeys.grants().size

        val revoked = assertIs<RevocationOutcome.Revoked>(w.laptop.revoke(w.persona.id, w.persona.key, w.tablet))
        val heldAfter = w.laptopKeys.grants().size

        assertAll(
            { assertEquals(3, held, "rig: the laptop holds all three passes") },
            { assertEquals(setOf(GrantAuthority.Key(toPersona.id), GrantAuthority.Key(toKey.id)), revoked.hostsToTell.toSet(), "both hosts that let the persona in") },
            { assertEquals(2, revoked.hostsToTell.size, "each once, and not the host that let the device in as itself") },
            { assertEquals(held, heldAfter, "a revocation erases no pass") },
        )
    }

    /**
     * A laptop that holds no pass for the persona names no host, though it holds one as itself: no
     * host this device knows has let the persona in.
     */
    @Test
    fun aDeviceHoldingNoPassForThePersonaNamesNoHost() = runTest {
        val w = world(DeviceRank.Trusted)
        val toDevice = scheme.generate()
        w.laptopKeys.keepGrant(pass(toDevice, GrantSubject.Key(w.laptopKeys.deviceKey().id)))

        val revoked = assertIs<RevocationOutcome.Revoked>(w.laptop.revoke(w.persona.id, w.persona.key, w.tablet))
        val held = w.laptopKeys.grants().size

        assertAll(
            { assertEquals(1, held, "rig: the laptop holds a pass as itself") },
            { assertEquals(emptyList(), revoked.hostsToTell, "no host to tell") },
        )
    }

    /**
     * A refused revocation names no host: [RevocationOutcome.Refused] carries none, though the
     * ordinary laptop holds a pass for the persona.
     */
    @Test
    fun aRefusedRevocationNamesNoHost() = runTest {
        val w = world(DeviceRank.Ordinary)
        w.laptopKeys.keepGrant(pass(scheme.generate(), GrantSubject.Persona(w.persona.id)))

        val write = w.laptop.revoke(w.persona.id, w.persona.key, w.tablet)

        assertIs<RevocationOutcome.Refused>(write, "an ordinary device's revocation: $write")
    }

    /**
     * The hosts are read before anything is signed: a key store that cannot list its passes throws,
     * and the laptop's key signed nothing, so the store keeps nothing and the tablet still speaks
     * for the persona. Read after the write instead, the revocation would be kept and its hosts lost.
     */
    @Test
    fun aKeyStoreThatCannotListItsPassesThrowsWithNothingSigned() = runTest {
        val w = world(DeviceRank.Trusted)
        var listable = true
        val unlistable = object : DeviceKeyStore by w.laptopKeys {
            override suspend fun grants(): List<Grant> = if (listable) w.laptopKeys.grants() else throw IllegalStateException("the passes cannot be listed")
        }
        val laptop = PersonaStore.open(w.laptopDurable, unlistable, scheme)
        val head = w.persona.key.lastSigned()
        listable = false

        val thrown = assertFailsWith<IllegalStateException> { laptop.revoke(w.persona.id, w.persona.key, w.tablet) }

        val after = assertNotNull(laptop.graph(w.persona.id))
        val headAfter = w.persona.key.lastSigned()
        assertAll(
            { assertEquals("the passes cannot be listed", thrown.message, "the key store's throw, unchanged") },
            { assertContentEquals(head, headAfter, "the laptop's key signed nothing") },
            { assertTrue(after.isValid(w.tablet), "so the tablet still speaks for the persona") },
        )
    }

    /** A trusted device revokes a lost one: the store keeps the revocation, so the tablet no longer speaks for the persona here. */
    @Test
    fun aTrustedDeviceRevokesALostOne() = runTest {
        val w = world(DeviceRank.Trusted)
        val tabletBefore = assertNotNull(w.laptop.graph(w.persona.id)).isValid(w.tablet)

        val written = assertIs<RevocationOutcome.Revoked>(w.laptop.revoke(w.persona.id, w.persona.key, w.tablet))

        val after = assertNotNull(w.laptop.graph(w.persona.id))
        val headAfter = w.persona.key.lastSigned()
        assertAll(
            { assertTrue(tabletBefore, "rig: the tablet speaks for the persona before") },
            { assertEquals(w.tablet, written.revocation.key, "the revocation names the tablet") },
            { assertContentEquals(written.revocation.wire, headAfter, "the laptop's key holds it as its head") },
            { assertTrue(after.statements.any { it.hash == written.revocation.hash }, "the store keeps the revocation") },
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
                    { assertIs<RevocationOutcome.Refused>(write, "an ordinary device's revocation: $write") },
                    { assertContentEquals(head, headAfter, "the ordinary device's key signed nothing") },
                    { assertEquals(before, after.statements.map { it.hash }, "the store kept nothing") },
                    { assertEquals(before, reopened.statements.map { it.hash }, "nor does a reopen find anything") },
                    { assertTrue(after.isValid(w.tablet), "the tablet still speaks for the persona") },
                )
            } else {
                listOf(
                    { assertIs<RevocationOutcome.Revoked>(write, "control, a trusted laptop: the same call signs") },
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

        val written = assertIs<RevocationOutcome.Revoked>(phone.revoke(p.id, laptop, tablet.id))

        val reopened = assertNotNull(PersonaStore.open(phoneDurable, phoneKeys, scheme).graph(p.id))
        assertAll(
            { assertTrue(reopened.statements.any { it.hash == written.revocation.hash }, "a reopen holds the revocation") },
            { assertFalse(reopened.isValid(tablet.id), "and the tablet stays revoked") },
            { assertTrue(reopened.isValid(laptop.id) && reopened.isValid(p.key.id), "and the laptop and phone still speak for the persona") },
        )
    }
}
