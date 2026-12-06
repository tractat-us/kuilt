@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.DurableStore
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
 * Retiring a persona through the device's [PersonaStore] (personas Task 8.2): [PersonaStore.retire]
 * and [PersonaStore.retireAsRecovery] sign the retirement, keep it, erase the passes it voids, and
 * answer with what the app does next ([RetirementOutcome.Retired]): the tombstone to show hosts, the
 * hosts to show it to, and the recovery methods nothing else needs.
 *
 * Nothing here touches a network: retirement completes on the device alone, since a bee host serves
 * one board and ends with it (spec § Rooms).
 */
class PersonaRetirementTest {
    private val scheme = FakeKeyScheme(Random(3957))
    private val keys: DeviceKeyStore = keysOver()
    private val durable = InMemoryDurableStore()

    private fun keysOver(): DeviceKeyStore =
        InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { newSealingKey() }

    private suspend fun newSealingKey(): PersonaSealingKey = PersonaSealingKey(scheme.generate().id.compressedPoint())

    private suspend fun open(keys: DeviceKeyStore = this.keys, durable: DurableStore = this.durable): PersonaStore =
        PersonaStore.open(durable, keys, scheme)

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: kotlin.test.fail("expected a written statement, got $write")

    private suspend fun pass(issuer: DeviceKey, authority: GrantAuthority, subject: GrantSubject, scope: GrantScope = GrantScope.AnyRoomOfIssuer): Grant =
        Grant.issue(issuer, authority, subject, scope, issuedAt = 1, notAfter = Grant.NO_EXPIRY)

    /**
     * A persona no host has heard of: the device holds no pass at all, so there is no host to tell,
     * and the retirement is done when the call returns. The persona stays held, retired, and the
     * retirement survives a reopen.
     */
    @Test
    fun retireWorksOfflineWithNoHostToTell() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val passesBefore = keys.grants()

        val outcome = assertIs<RetirementOutcome.Retired>(store.retire(p.id, p.key))

        val reopened = open()
        assertAll(
            { assertEquals(emptyList(), passesBefore, "rig: the device holds no pass") },
            { assertEquals(emptyList(), outcome.hostsToTell, "no host to tell") },
            { assertTrue(outcome.tombstone.isRetired, "the tombstone is retired") },
            { assertTrue(outcome.tombstone.statements.any { it.hash == outcome.retirement.hash }, "and holds the retirement") },
            { assertTrue(assertNotNull(store.graph(p.id)).isRetired, "the store keeps the retirement") },
            { assertTrue(assertNotNull(reopened.graph(p.id)).isRetired, "and so does a reopen") },
        )
    }

    /**
     * The phone retires the persona and sends the retirement to the laptop, its other device, which
     * merges it. Each forgets the persona afterwards, and each keeps the tombstone, so either can still
     * show a host that has not heard. The control is the laptop before the merge, not retired.
     */
    @Test
    fun retirementKeepsATombstoneOnTheOwnersDevices() = runTest {
        val phoneDurable = InMemoryDurableStore()
        val laptopKeys = keysOver()
        val laptopDurable = InMemoryDurableStore()
        val phone = open(durable = phoneDurable)
        val laptop = open(keys = laptopKeys, durable = laptopDurable)
        val p = phone.mint(Random(1))
        val laptopKey = laptopKeys.newPersonaKey()
        written(phone.endorse(p.id, p.key, laptopKey.id, laptopKey.sealingKey, DeviceRank.Trusted))
        assertNotNull(laptop.adopt(laptopKey, assertNotNull(phone.graph(p.id))))
        val laptopRetiredBefore = assertNotNull(laptop.graph(p.id)).isRetired

        val outcome = assertIs<RetirementOutcome.Retired>(phone.retire(p.id, p.key))
        laptop.merge(p.id, listOf(outcome.retirement))
        phone.forget(p.id)
        laptop.forget(p.id)

        val phoneTomb = open(durable = phoneDurable).tombstone(p.id)
        val laptopTomb = open(keys = laptopKeys, durable = laptopDurable).tombstone(p.id)
        assertAll(
            { assertFalse(laptopRetiredBefore, "control: the laptop's persona is not retired before it hears") },
            { assertTrue(assertNotNull(phoneTomb, "the phone keeps a tombstone").isRetired) },
            { assertTrue(assertNotNull(laptopTomb, "the laptop keeps a tombstone").isRetired) },
            { assertTrue(assertNotNull(laptopTomb).statements.any { it.hash == outcome.retirement.hash }, "the laptop's holds the phone's retirement") },
        )
    }

    /**
     * Retiring erases every pass naming the persona or one of its keys, as subject or as issuer, and
     * no other: the device's own pass and another persona's stay.
     */
    @Test
    fun retirementPrunesPassesNamingThePersona() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val other = store.mint(Random(2))
        val host = scheme.generate()
        val me = GrantSubject.Key(keys.deviceKey().id)
        val naming = setOf(
            pass(host, GrantAuthority.Key(host.id), GrantSubject.Persona(p.id)),
            pass(host, GrantAuthority.Key(host.id), GrantSubject.Key(p.key.id)),
            pass(host, GrantAuthority.Persona(p.id, host.id), me),
        )
        val notNaming = setOf(
            pass(host, GrantAuthority.Key(host.id), me),
            pass(host, GrantAuthority.Key(host.id), GrantSubject.Persona(other.id)),
        )
        (naming + notNaming).forEach { keys.keepGrant(it) }
        val before = keys.grants().toSet()

        assertIs<RetirementOutcome.Retired>(store.retire(p.id, p.key))
        val after = keys.grants().toSet()

        assertAll(
            { assertEquals(naming + notNaming, before, "rig: every pass is held before the retirement") },
            { assertEquals(notNaming, after, "the passes naming the retired persona are gone, and only those") },
        )
    }

    /**
     * The hosts to tell are the issuers of every pass the persona holds, each once: a pass to the
     * persona, a pass to its key on this device, one to a sibling key it endorsed, and a persona host's
     * pass. A host whose only passes name the device or another persona is not among them, and nor is
     * the persona itself where it issued a pass this device holds, in its name or by its key: a pass the
     * persona issued is not one it holds. They are read before the retirement erases the passes, which
     * the last arm checks it did.
     */
    @Test
    fun hostsToTellAreEveryIssuerOfAHeldPass() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val other = store.mint(Random(2))
        val sibling = scheme.generate().id
        written(store.endorse(p.id, p.key, sibling, newSealingKey(), DeviceRank.Ordinary))
        val a = scheme.generate()
        val b = scheme.generate()
        val c = scheme.generate()
        val d = scheme.generate()
        val e = scheme.generate()
        val bAsPersona = GrantAuthority.Persona(open(keys = keysOver(), durable = InMemoryDurableStore()).mint(Random(9)).id, b.id)
        val held = listOf(
            pass(a, GrantAuthority.Key(a.id), GrantSubject.Persona(p.id)),
            pass(a, GrantAuthority.Key(a.id), GrantSubject.Key(p.key.id), GrantScope.Room("board")),
            pass(b, bAsPersona, GrantSubject.Key(p.key.id)),
            pass(c, GrantAuthority.Key(c.id), GrantSubject.Key(sibling)),
            pass(d, GrantAuthority.Key(d.id), GrantSubject.Key(keys.deviceKey().id)),
            pass(d, GrantAuthority.Key(d.id), GrantSubject.Persona(other.id)),
            pass(e, GrantAuthority.Persona(p.id, e.id), GrantSubject.Key(keys.deviceKey().id)),
            pass(p.key, GrantAuthority.Key(p.key.id), GrantSubject.Key(keys.deviceKey().id)),
        )
        val issuedByThePersona = setOf(GrantAuthority.Persona(p.id, e.id), GrantAuthority.Key(p.key.id))
        held.forEach { keys.keepGrant(it) }
        val before = keys.grants().toSet()

        val outcome = assertIs<RetirementOutcome.Retired>(store.retire(p.id, p.key))
        val after = keys.grants()

        assertAll(
            { assertEquals(held.toSet(), before, "rig: every pass is held") },
            { assertEquals(setOf(GrantAuthority.Key(a.id), bAsPersona, GrantAuthority.Key(c.id)), outcome.hostsToTell.toSet(), "every issuer of a pass the persona holds") },
            { assertEquals(3, outcome.hostsToTell.size, "each once") },
            { assertTrue(outcome.hostsToTell.none { it in issuedByThePersona }, "and not the persona, for a pass it issued") },
            { assertTrue(issuedByThePersona.all { issuer -> before.any { it.issuer == issuer } }, "rig: the device holds a pass the persona issued, by name and by key") },
            { assertTrue(after.none { it.issuer in outcome.hostsToTell }, "rig: the retirement erased those passes, so they were read first") },
        )
    }

    /**
     * A persona whose inception commits two recovery methods, one of which also serves another persona
     * on this device, is retired by the other one. Only it is offered for removal. A device cannot
     * retire a persona that commits a recovery method, and is refused with nothing changed.
     */
    @Test
    fun recoveryMethodsToOfferServeOnlyThisPersona() = runTest {
        val store = open()
        val only = scheme.generate().asStatementSigner()
        val shared = scheme.generate().asStatementSigner()
        val p = store.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(only.key) }, RecoveryKeySource { RecordedRecovery.P256(shared.key) }))
        val q = store.mint(Random(2), listOf(RecoveryKeySource { RecordedRecovery.P256(shared.key) }))
        store.recordRecovery(p.id, RecordedRecovery.P256(only.key))
        store.recordRecovery(p.id, RecordedRecovery.P256(shared.key))
        store.recordRecovery(q.id, RecordedRecovery.P256(shared.key))
        val host = scheme.generate()
        val toPersona = pass(host, GrantAuthority.Key(host.id), GrantSubject.Persona(p.id))
        keys.keepGrant(toPersona)

        val byDevice = store.retire(p.id, p.key)
        val passesAfterRefusal = keys.grants()
        val outcome = assertIs<RetirementOutcome.Retired>(store.retireAsRecovery(p.id, only))

        assertAll(
            { assertIs<RetirementOutcome.Refused>(byDevice, "a device does not retire a persona that commits a recovery method") },
            { assertEquals(listOf(toPersona), passesAfterRefusal, "and the refusal erases nothing") },
            { assertEquals(listOf(only.key), outcome.recoveryMethodsToOffer, "the method serving only this persona, and not the shared one") },
            { assertEquals(listOf<GrantAuthority>(GrantAuthority.Key(host.id)), outcome.hostsToTell) },
            { assertTrue(assertNotNull(store.graph(p.id)).isRetired, "the recovery method retired it") },
            { assertFalse(assertNotNull(store.graph(q.id)).isRetired, "and not the other persona") },
        )
    }

    /** A persona retired already is refused, and the call changes nothing. */
    @Test
    fun retiringARetiredPersonaIsRefused() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val first = store.retire(p.id, p.key)

        val again = store.retire(p.id, p.key)

        assertAll(
            { assertIs<RetirementOutcome.Retired>(first, "rig: the first retirement signed") },
            { assertIs<RetirementOutcome.Refused>(again, "the second is refused") },
        )
    }
}
