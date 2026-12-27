@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Two personas on one device, where the graph of one, `theirs`, endorses the key the device uses for
 * the other, `mine` (#4556). Anyone who knows a device's public key can write that endorsement, so it
 * says nothing about whose passes the key's are: ending `theirs` leaves the passes of `mine`.
 *
 * `theirs` is minted on another device, [elsewhere], which endorses both keys and then admits this one.
 */
class PersonaStoreEndorsedKeyTest {
    private val scheme = FakeKeyScheme(Random(4556))
    private val keys = Rigged(keysOver())
    private val durable = InMemoryDurableStore()
    private val elsewhereKeys = keysOver()
    private val elsewhereDurable = InMemoryDurableStore()

    private fun keysOver(): DeviceKeyStore =
        InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { newSealingKey() }

    private suspend fun newSealingKey(): PersonaSealingKey = PersonaSealingKey(scheme.generate().id.compressedPoint())

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys, scheme)

    private suspend fun elsewhere(): PersonaStore = PersonaStore.open(elsewhereDurable, elsewhereKeys, scheme)

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    /** `theirs`, held by [store] under a key of its own, with [endorsed] endorsed in its graph too. */
    private suspend fun joinPersonaEndorsing(store: PersonaStore, endorsed: DidKey): StoredPersona {
        val elsewhere = elsewhere()
        val minted = elsewhere.mint(Random(1))
        written(elsewhere.endorse(minted.id, minted.key, endorsed, newSealingKey(), DeviceRank.Ordinary))
        val own = keys.newPersonaKey()
        written(elsewhere.endorse(minted.id, minted.key, own.id, own.sealingKey, DeviceRank.Trusted))
        return assertNotNull(store.adopt(own, assertNotNull(elsewhere.graph(minted.id))), "rig: this device holds theirs")
    }

    /** The retirement of [theirs], signed on [elsewhere]. */
    private suspend fun retiredElsewhere(theirs: StoredPersona): Retirement {
        val elsewhere = elsewhere()
        val minted = elsewhere.personas().single { it.id == theirs.id }
        return assertIs<RetirementOutcome.Retired>(elsewhere.retire(minted.id, minted.key)).retirement
    }

    private suspend fun passFrom(host: DeviceKey, subject: GrantSubject): Grant =
        Grant.issue(host, GrantAuthority.Key(host.id), subject, GrantScope.AnyRoomOfIssuer, issuedAt = 1, notAfter = Grant.NO_EXPIRY)

    /** One host's passes to each persona: [ofMine] to its key here, [ofTheirs] to its id and to its key here. */
    private class Passes(val ofMine: Set<Grant>, val ofTheirs: Set<Grant>) {
        val all: Set<Grant> get() = ofMine + ofTheirs
    }

    private suspend fun keepPasses(mine: DidKey, theirs: StoredPersona): Passes {
        val host = scheme.generate()
        val passes = Passes(
            ofMine = setOf(passFrom(host, GrantSubject.Key(mine))),
            ofTheirs = setOf(passFrom(host, GrantSubject.Persona(theirs.id)), passFrom(host, GrantSubject.Key(theirs.key.id))),
        )
        passes.all.forEach { keys.keepGrant(it) }
        check(keys.grants().toSet() == passes.all) { "rig: every pass is held" }
        return passes
    }

    private fun endorses(store: PersonaStore, theirs: StoredPersona, key: DidKey): Boolean =
        assertNotNull(store.graph(theirs.id)).statements.any { it is Endorsement && it.key == key }

    @Test
    fun forgettingAPersonaKeepsThePassesOfAnotherWhoseKeyItEndorses() = runTest {
        val store = open()
        val mine = store.mint(Random(2))
        val theirs = joinPersonaEndorsing(store, mine.key.id)
        val passes = keepPasses(mine.key.id, theirs)
        val endorsed = endorses(store, theirs, mine.key.id)

        store.forget(theirs.id)

        val after = keys.grants().toSet()
        assertAll(
            { assertTrue(endorsed, "rig: the forgotten graph endorses the other persona's key") },
            { assertEquals(listOf(mine.id), store.personas().map { it.id }, "rig: the persona is forgotten, the other held") },
            { assertEquals(passes.ofMine, after, "the other persona's pass stays, and the forgotten one's go") },
        )
    }

    @Test
    fun aMergedRetirementKeepsThePassesOfAnotherPersonaWhoseKeyItEndorses() = runTest {
        val store = open()
        val mine = store.mint(Random(2))
        val theirs = joinPersonaEndorsing(store, mine.key.id)
        val passes = keepPasses(mine.key.id, theirs)

        val merged = store.merge(theirs.id, listOf(retiredElsewhere(theirs)))

        val after = keys.grants().toSet()
        assertAll(
            { assertTrue(merged.graph.isRetired, "rig: the merge retired it") },
            { assertTrue(endorses(store, theirs, mine.key.id), "rig: the retired graph endorses the other persona's key") },
            { assertEquals(passes.ofMine, after, "the other persona's pass stays, and the retired one's go") },
        )
    }

    /** The erase after the merge fails, standing in for a crash, so [PersonaStore.open] finds the persona retired with its passes. */
    @Test
    fun aRetiredPersonaFoundAtOpenKeepsThePassesOfAnotherWhoseKeyItEndorses() = runTest {
        val store = open()
        val mine = store.mint(Random(2))
        val theirs = joinPersonaEndorsing(store, mine.key.id)
        val passes = keepPasses(mine.key.id, theirs)
        val retirement = retiredElsewhere(theirs)
        keys.failNextForgetGrants = true
        val crash = try {
            store.merge(theirs.id, listOf(retirement))
            null
        } catch (e: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            e
        }
        val afterCrash = keys.grants().toSet()

        val reopened = open()

        val after = keys.grants().toSet()
        assertAll(
            { assertEquals(Rigged.ERASE_FAILED, crash?.message, "rig: the erase after the merge failed") },
            { assertEquals(passes.all, afterCrash, "rig: so every pass was still held") },
            { assertTrue(assertNotNull(reopened.graph(theirs.id)).isRetired, "rig: the open found it retired") },
            { assertEquals(passes.ofMine, after, "the open keeps the other persona's pass, and erases the retired one's") },
        )
    }

    /**
     * The key endorsed is one `mine` had before its current one. It is still bound to `mine`, and a pass
     * can name it, also after a reopen, which hands out the current key only.
     */
    @Test
    fun aFormerKeyOfAnotherPersonaKeepsItsPassesAfterAReopen() = runTest {
        val first = open()
        val mine = first.mint(Random(2))
        val second = keys.newPersonaKey()
        written(first.endorse(mine.id, mine.key, second.id, second.sealingKey, DeviceRank.Trusted))
        val regenerated = assertNotNull(first.adopt(second, assertNotNull(first.graph(mine.id))))
        val theirs = joinPersonaEndorsing(first, mine.key.id)
        val passes = keepPasses(mine.key.id, theirs)

        val store = open()
        store.forget(theirs.id)

        val after = keys.grants().toSet()
        assertAll(
            { assertEquals(2, regenerated.generation, "rig: the endorsed key is a former one") },
            { assertEquals(passes.ofMine, after, "the former key's pass stays") },
        )
    }

    /**
     * The key of `mine` does not read back, so nothing says which of the keys its graph names it is. A
     * pass to any of them stays: the record may read back at the next open, and an erased pass does not.
     */
    @Test
    fun aKeyThatDoesNotReadBackKeepsItsPasses() = runTest {
        val first = open()
        val mine = first.mint(Random(2))
        val theirs = joinPersonaEndorsing(first, mine.key.id)
        val passes = keepPasses(mine.key.id, theirs)

        keys.unreadable = setOf(mine.key.handle)
        val store = open()
        val hidden = store.personas().map { it.id }
        store.forget(theirs.id)

        val after = keys.grants().toSet()
        assertAll(
            { assertEquals(listOf(theirs.id), hidden, "rig: the other persona's key did not read back") },
            { assertEquals(passes.ofMine, after, "its pass stays") },
        )
    }

    /**
     * The endorsement the other way: the graph of the persona that stays endorses the forgotten one's
     * key on this device. It does not keep the forgotten persona's passes, whether or not the staying
     * persona's own key reads back.
     */
    @Test
    fun anEndorsementByAnotherPersonaDoesNotKeepAForgottenPersonasPasses() = runTest {
        for (readsBack in listOf(true, false)) {
            keys.unreadable = emptySet()
            val first = open()
            val staying = first.mint(Random(if (readsBack) 2 else 3))
            val forgotten = first.mint(Random(if (readsBack) 4 else 5))
            written(first.endorse(staying.id, staying.key, forgotten.key.id, newSealingKey(), DeviceRank.Ordinary))
            val host = scheme.generate()
            val toStaying = passFrom(host, GrantSubject.Persona(staying.id))
            val toForgotten = passFrom(host, GrantSubject.Key(forgotten.key.id))
            listOf(toStaying, toForgotten).forEach { keys.keepGrant(it) }

            if (!readsBack) keys.unreadable = setOf(staying.key.handle)
            val store = open()
            val stayingRead = store.personas().any { it.id == staying.id }
            store.forget(forgotten.id)

            val after = keys.grants()
            assertAll(
                { assertEquals(readsBack, stayingRead, "rig: whether the staying persona's key reads back") },
                { assertTrue(toStaying in after, "the staying persona's pass stays, reads back: $readsBack") },
                { assertTrue(toForgotten !in after, "the forgotten persona's pass goes, reads back: $readsBack") },
            )
        }
    }

    /**
     * A key both graphs name that this device uses for neither, while the other persona has had two keys
     * here, both of which read back at the reopen. So the store can tell the key is neither, and its pass goes.
     */
    @Test
    fun aKeyBothPersonasEndorseAndNeitherUsesLosesItsPass() = runTest {
        val first = open()
        val staying = first.mint(Random(2))
        val second = keys.newPersonaKey()
        written(first.endorse(staying.id, staying.key, second.id, second.sealingKey, DeviceRank.Trusted))
        val regenerated = assertNotNull(first.adopt(second, assertNotNull(first.graph(staying.id))))
        val forgotten = first.mint(Random(3))
        val shared = scheme.generate().id
        written(first.endorse(staying.id, staying.key, shared, newSealingKey(), DeviceRank.Ordinary))
        written(first.endorse(forgotten.id, forgotten.key, shared, newSealingKey(), DeviceRank.Ordinary))
        keys.keepGrant(passFrom(scheme.generate(), GrantSubject.Key(shared)))
        val before = keys.grants().size

        val store = open()
        store.forget(forgotten.id)

        val after = keys.grants()
        assertAll(
            { assertEquals(2, regenerated.generation, "rig: the staying persona has a former key") },
            { assertEquals(1, before, "rig: the pass was held") },
            { assertEquals(emptyList(), after, "the forgotten persona's endorsed key loses its pass") },
        )
    }

    /** Forgetting every persona leaves no pass behind for want of another persona to erase it. */
    @Test
    fun forgetPersonasErasesThePassesOfBoth() = runTest {
        val store = open()
        val mine = store.mint(Random(2))
        val theirs = joinPersonaEndorsing(store, mine.key.id)
        keepPasses(mine.key.id, theirs)
        val toDevice = passFrom(scheme.generate(), GrantSubject.Key(keys.deviceKey().id))
        keys.keepGrant(toDevice)

        store.forgetPersonas()

        assertEquals(listOf(toDevice), keys.grants(), "only the device's own pass stays")
    }

    /**
     * The hosts to tell of a revocation or a retirement are those holding a pass to that persona. The
     * other persona's host never let it in, and rejoining there would show it that both are one device.
     */
    @Test
    fun theOtherPersonasHostIsNotToldOfARevocationOrARetirement() = runTest {
        val store = open()
        val mine = store.mint(Random(2))
        val theirs = store.mint(Random(3))
        written(store.endorse(theirs.id, theirs.key, mine.key.id, newSealingKey(), DeviceRank.Ordinary))
        val lost = scheme.generate().id
        written(store.endorse(theirs.id, theirs.key, lost, newSealingKey(), DeviceRank.Ordinary))
        val myHost = scheme.generate()
        val theirHost = scheme.generate()
        val toMine = passFrom(myHost, GrantSubject.Key(mine.key.id))
        listOf(toMine, passFrom(theirHost, GrantSubject.Key(theirs.key.id))).forEach { keys.keepGrant(it) }
        val told = listOf<GrantAuthority>(GrantAuthority.Key(theirHost.id))

        val revoked = assertIs<RevocationOutcome.Revoked>(store.revoke(theirs.id, theirs.key, lost))
        val retired = assertIs<RetirementOutcome.Retired>(store.retire(theirs.id, theirs.key))

        val after = keys.grants()
        assertAll(
            { assertEquals(told, revoked.hostsToTell, "the revocation names its own host only") },
            { assertEquals(told, retired.hostsToTell, "and so does the retirement") },
            { assertEquals(listOf(toMine), after, "which erases the pass from that host only") },
        )
    }

    /** A persona this device has had two keys for, the [former] one of which does not read back. */
    private class HalfRead(val id: PersonaId, val former: DidKey)

    /**
     * A persona minted in [store], endorsing [alsoEndorsed], then moved to a second key. The first stops
     * reading back at the next [open], so the store cannot tell which key its graph names is the first.
     */
    private suspend fun halfRead(store: PersonaStore, seed: Int, alsoEndorsed: DidKey? = null): HalfRead {
        val minted = store.mint(Random(seed))
        if (alsoEndorsed != null) written(store.endorse(minted.id, minted.key, alsoEndorsed, newSealingKey(), DeviceRank.Ordinary))
        val second = keys.newPersonaKey()
        written(store.endorse(minted.id, minted.key, second.id, second.sealingKey, DeviceRank.Trusted))
        val moved = assertNotNull(store.adopt(second, assertNotNull(store.graph(minted.id))))
        check(moved.key.id == second.id) { "rig: the second key is the current one" }
        keys.unreadable += minted.key.handle
        return HalfRead(minted.id, minted.key.id)
    }

    /** This device's current key for [persona], which reads back. */
    private fun PersonaStore.keyFor(persona: HalfRead): PersonaDeviceKey = personas().single { it.id == persona.id }.key

    /**
     * Neither the former key of `mine` nor one of `theirs` reads back, and `theirs` endorses the former
     * key of `mine` (#4581). Whose it is cannot be told, so its host is named: one never told goes on
     * admitting the key until the pass runs out.
     */
    @Test
    fun aHostKnownOnlyFromAKeyAnotherPersonaMayUseIsToldOfARevocation() = runTest {
        val first = open()
        val mine = halfRead(first, seed = 2)
        halfRead(first, seed = 3, mine.former)
        val host = scheme.generate()
        keys.keepGrant(passFrom(host, GrantSubject.Key(mine.former)))

        val store = open()
        val by = store.keyFor(mine)
        val revoked = assertIs<RevocationOutcome.Revoked>(store.revoke(mine.id, by, mine.former, keep = setOf(by.id)))

        assertEquals(listOf<GrantAuthority>(GrantAuthority.Key(host.id)), revoked.hostsToTell)
    }

    /** As the revocation, but the pass itself stays: it may be the other persona's, and an erased one never comes back. */
    @Test
    fun aHostKnownOnlyFromAKeyAnotherPersonaMayUseIsToldOfARetirement() = runTest {
        val first = open()
        val mine = halfRead(first, seed = 2)
        halfRead(first, seed = 3, mine.former)
        val host = scheme.generate()
        val pass = passFrom(host, GrantSubject.Key(mine.former))
        keys.keepGrant(pass)

        val store = open()
        val retired = assertIs<RetirementOutcome.Retired>(store.retire(mine.id, store.keyFor(mine)))

        val after = keys.grants()
        assertAll(
            { assertEquals(listOf<GrantAuthority>(GrantAuthority.Key(host.id)), retired.hostsToTell, "its host is named") },
            { assertEquals(listOf(pass), after, "and the pass stays, since the other persona may use the key") },
        )
    }

    /**
     * Two personas that each may use one key. The first to retire leaves the key's pass to the other; the
     * second erases it, since a retired persona has no pass to keep.
     */
    @Test
    fun theSecondOfTwoRetirementsErasesThePassBothMayHold() = runTest {
        val first = open()
        val shared = scheme.generate().id
        val one = halfRead(first, seed = 2, shared)
        val other = halfRead(first, seed = 3, shared)
        val pass = passFrom(scheme.generate(), GrantSubject.Key(shared))
        keys.keepGrant(pass)

        val store = open()
        assertIs<RetirementOutcome.Retired>(store.retire(one.id, store.keyFor(one)))
        val between = keys.grants()
        assertIs<RetirementOutcome.Retired>(store.retire(other.id, store.keyFor(other)))

        val after = keys.grants()
        assertAll(
            { assertEquals(listOf(pass), between, "the live persona's pass stays") },
            { assertEquals(emptyList(), after, "and goes when that one retires too") },
        )
    }

    /** As the two retirements, for two forgets that overlap: the second runs whole between the first's mark and its erase. */
    @Test
    fun ofTwoOverlappingForgetsOneErasesThePassBothMayHold() = runTest {
        val first = open()
        val shared = scheme.generate().id
        val one = halfRead(first, seed = 2, shared)
        val other = halfRead(first, seed = 3, shared)
        keys.keepGrant(passFrom(scheme.generate(), GrantSubject.Key(shared)))

        val store = open()
        var overlapped = 0
        keys.beforeListing = {
            keys.beforeListing = null
            overlapped++
            assertEquals(listOf(other.id), store.personas().map { it.id }, "rig: the first forget has marked, and the other persona is still held")
            store.forget(other.id)
        }
        store.forget(one.id)

        val after = keys.grants()
        assertAll(
            { assertEquals(1, overlapped, "rig: the second forget ran inside the first") },
            { assertEquals(emptyList(), store.personas(), "rig: both are forgotten") },
            { assertEquals(emptyList(), after, "one of them erased the pass") },
        )
    }

    /** A key store that refuses to read the [unreadable] keys, and whose next [forgetGrants], once armed, throws and erases nothing. */
    private class Rigged(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var unreadable: Set<PersonaKeyHandle> = emptySet()
        var failNextForgetGrants = false

        /** Runs before the keys are listed, which a forget does between its mark and its erase. */
        var beforeListing: (suspend () -> Unit)? = null

        override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
            beforeListing?.invoke()
            return inner.personaKeyHandles()
        }

        override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? {
            check(handle !in unreadable) { "the record under ${handle.value} is damaged" }
            return inner.personaKey(handle)
        }

        override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>) {
            if (failNextForgetGrants) {
                failNextForgetGrants = false
                throw IllegalStateException(ERASE_FAILED)
            }
            inner.forgetGrants(persona, keys)
        }

        companion object {
            const val ERASE_FAILED = "the key store failed to erase the passes"
        }
    }
}
