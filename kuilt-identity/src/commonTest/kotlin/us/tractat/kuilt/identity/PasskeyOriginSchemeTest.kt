@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaKeyStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * An app's accepted passkey origins, from its key store to every check (#4291): the list rides on the
 * store's [KeyScheme], so a [PersonaStore] opened on the store and a [PersonaCache] built from it judge
 * an Android app's passkey alike, and a host that lists nothing refuses what the device kept.
 */
class PasskeyOriginSchemeTest {
    private val android = PasskeyOrigin.androidApp(ByteArray(32) { it.toByte() })
    private val otherApp = PasskeyOrigin.androidApp(ByteArray(32) { (it + 1).toByte() })

    /**
     * The end-to-end case, on the fake scheme. The device mints a persona whose recovery method is a
     * passkey, then the passkey, signing from the Android app, endorses a new device key. The device's
     * own store keeps it, and a host whose store lists the same origin caches it with the new key
     * valid. A host that lists nothing refuses the endorsement, and so does a device that lists nothing,
     * which is the control that the origin is what decides. Another app's origin is refused even where
     * the list is set.
     */
    @Test
    fun anAndroidPasskeyStatementCountsWhereBothStoresListItsOrigin() = runTest {
        val scheme = FakeKeyScheme(Random(4291))
        endToEnd(
            deviceKeys = { fakePersonaKeyStore(scheme) },
            hostKeys = { fakeKeyStore(9, scheme) },
            passkeyKey = fakeDeviceKey(5),
        )
    }

    /** [anAndroidPasskeyStatementCountsWhereBothStoresListItsOrigin] on real P-256, the scheme an app ships. */
    @Test
    fun anAndroidPasskeyStatementCountsWhereBothStoresListItsOriginOnP256() = runTest {
        endToEnd(
            deviceKeys = { InMemoryDeviceKeyStore() },
            hostKeys = { InMemoryDeviceKeyStore() },
            passkeyKey = DeviceKey.generate(),
        )
    }

    private suspend fun endToEnd(deviceKeys: () -> DeviceKeyStore, hostKeys: () -> DeviceKeyStore, passkeyKey: DeviceKey) {
        val listing = setOf(android)
        val keys = deviceKeys().acceptingPasskeyOrigins(listing)
        val device = PersonaStore.open(InMemoryDurableStore(), keys)
        val onItsSite = FakePasskey(passkeyKey, "a.example")
        val inTheApp = FakePasskey(passkeyKey, "a.example", origin = android.value)
        val inAnotherApp = FakePasskey(passkeyKey, "a.example", origin = otherApp.value)
        val persona = device.mint(Random(7), listOf(RecoveryKeySource { RecordedRecovery.Passkey(onItsSite.key, "a.example", byteArrayOf(9)) }))
        val newcomer = keys.newPersonaKey()
        val fromAnotherApp = device.endorseAsRecovery(persona.id, inAnotherApp, newcomer.id, newcomer.sealingKey, DeviceRank.Trusted)
        val endorsed = device.endorseAsRecovery(persona.id, inTheApp, newcomer.id, newcomer.sealingKey, DeviceRank.Trusted)
        val statements = checkNotNull(device.graph(persona.id)).statements

        val listingHost = PersonaCache.inMemory(bound = 16, hostKeys().acceptingPasskeyOrigins(listing))
        val plainHost = PersonaCache.inMemory(bound = 16, hostKeys())
        val listingMerge = checkNotNull(listingHost.merge(persona.id, statements, presenterAdmitted = true, now = 0L))
        val plainMerge = checkNotNull(plainHost.merge(persona.id, statements, presenterAdmitted = true, now = 0L))

        val plainDevice = PersonaStore.open(InMemoryDurableStore(), deviceKeys())
        val plainPersona = plainDevice.mint(Random(8), listOf(RecoveryKeySource { RecordedRecovery.Passkey(onItsSite.key, "a.example", byteArrayOf(9)) }))
        val plainNewcomer = plainDevice.endorseAsRecovery(plainPersona.id, inTheApp, newcomer.id, newcomer.sealingKey, DeviceRank.Trusted)

        assertAll(
            { assertIs<PersonaWrite.Refused>(fromAnotherApp, "another app's origin is refused where only this app's is listed: $fromAnotherApp") },
            { assertIs<PersonaWrite.Written<*>>(endorsed, "the device's own store keeps the app's endorsement: $endorsed") },
            { assertTrue(checkNotNull(device.graph(persona.id)).isValid(newcomer.id), "the device holds the new key valid") },
            { assertTrue(listingMerge.graph.isValid(newcomer.id), "a host listing the origin holds the new key valid") },
            { assertEquals(statements.size, listingMerge.graph.statements.size, "and caches every statement the device holds") },
            { assertFalse(plainMerge.graph.isValid(newcomer.id), "a host listing nothing does not") },
            { assertEquals(1, plainMerge.refused.size, "it refuses the endorsement alone: ${plainMerge.refused}") },
            { assertIs<PersonaWrite.Refused>(plainNewcomer, "control: a device listing nothing refuses the same signature: $plainNewcomer") },
        )
    }

    /**
     * A room asks its persona cache [PersonaCache.checksSignaturesLike] of its own scheme, and a cache
     * accepting other passkey origins is refused as surely as one in another scheme: a different list,
     * a longer one, and none at all against some, both ways round.
     */
    @Test
    fun checksSignaturesLikeRefusesACacheListingOtherOrigins() = runTest {
        val scheme = FakeKeyScheme(Random(4291))
        fun store(vararg origins: String) = fakeKeyStore(9, scheme).acceptingPasskeyOrigins(origins.map(::PasskeyOrigin).toSet())
        fun cache(vararg origins: String) = PersonaCache.inMemory(bound = 1, store(*origins))
        val android = android.value
        val otherApp = otherApp.value
        assertAll(
            { assertTrue(cache(android).checksSignaturesLike(store(android).keyScheme), "the same list matches") },
            { assertTrue(cache(android, otherApp).checksSignaturesLike(store(otherApp, android).keyScheme), "in any order") },
            { assertTrue(cache().checksSignaturesLike(store().keyScheme), "and so do two empty ones") },
            { assertFalse(cache(android).checksSignaturesLike(store(otherApp).keyScheme), "another origin does not") },
            { assertFalse(cache(android, otherApp).checksSignaturesLike(store(android).keyScheme), "nor a longer list") },
            { assertFalse(cache(android).checksSignaturesLike(store().keyScheme), "nor a list against none") },
            { assertFalse(cache().checksSignaturesLike(store(android).keyScheme), "nor none against a list") },
            { assertFalse(cache(android).checksSignaturesLike(KeyScheme.P256.listing(setOf(PasskeyOrigin(android)))), "nor the same list in another scheme") },
        )
    }

    /**
     * The default is the shipped rule: an empty list hands back the very store, whose scheme is
     * [KeyScheme.P256] and lists nothing. A new list replaces the old rather than adding to it, and
     * emptying it gives back the store it started from.
     */
    @Test
    fun anEmptyListIsTheShippedScheme() {
        val shipped = InMemoryDeviceKeyStore()
        val listing = shipped.acceptingPasskeyOrigins(setOf(android))
        val relisted = listing.acceptingPasskeyOrigins(setOf(otherApp))
        assertAll(
            { assertSame(shipped, shipped.acceptingPasskeyOrigins(emptySet()), "an empty list is the store itself") },
            { assertSame(KeyScheme.P256, shipped.keyScheme, "whose scheme is P-256") },
            { assertEquals(emptySet(), KeyScheme.P256.passkeyOrigins, "and lists no origin") },
            { assertEquals(setOf(android), listing.keyScheme.passkeyOrigins, "rig: a list is listed") },
            { assertTrue(listing.keyScheme.signsLike(KeyScheme.P256), "and signs as P-256 still") },
            { assertEquals(setOf(otherApp), relisted.keyScheme.passkeyOrigins, "a new list replaces the old") },
            { assertSame(shipped, listing.acceptingPasskeyOrigins(emptySet()), "and emptying it is the store it began as") },
        )
    }
}
