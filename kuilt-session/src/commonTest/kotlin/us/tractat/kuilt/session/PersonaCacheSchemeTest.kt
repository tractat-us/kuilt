@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, us.tractat.kuilt.identity.IdentityInternalApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.EphemeralPersona
import us.tractat.kuilt.identity.PasskeyOrigin
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaSealingKey
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.acceptingPasskeyOrigins
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

/**
 * A host whose persona cache checks signatures in another scheme than its device would cache nothing
 * and refuse no revoked device, so the room refuses it. It refuses before it opens a seam, so the
 * pattern is still free for the corrected host.
 */
class PersonaCacheSchemeTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }

    private fun admission(personas: PersonaCache) = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas)

    @Test
    fun aCacheInAnotherSchemeIsRefusedBeforeTheSeamOpens() = runTest {
        val loom = InMemoryLoom()
        val hosting = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(90), actAs = { ActAs.Device })
        val pattern = Pattern("scheme")

        // The device signs in the fake scheme; this cache checks P-256.
        val refused = assertFailsWith<IllegalArgumentException> { hosting.host(pattern, admission = admission(PersonaCache.inMemory(64))) }
        val room = hosting.host(pattern, admission = admission(fakePersonaCache()))

        assertAll(
            { assertEquals(true, refused.message?.contains("another key scheme"), "refused for the scheme: ${refused.message}") },
            { assertEquals(SessionRole.Host, room.role.value) },
        )
    }

    /**
     * A host whose key store lists an Android app's passkey origin (#4291) is refused beside a cache
     * that lists none, built in the same fake scheme, since the cache would refuse a passkey's statement
     * the room accepts. A cache built from the room's own store is taken, and the pattern was still free
     * for it.
     */
    @Test
    fun aCacheListingOtherPasskeyOriginsIsRefusedBeforeTheSeamOpens() = runTest {
        val scheme = FakeKeyScheme(Random(91))
        val keys = fakeKeyStore(91, scheme).acceptingPasskeyOrigins(setOf(PasskeyOrigin.androidApp(ByteArray(32))))
        val hosting = SeamHostRoomFactory(InMemoryLoom(), backgroundScope, clock, keys, actAs = { ActAs.Device })
        val pattern = Pattern("origins")

        val refused = assertFailsWith<IllegalArgumentException> { hosting.host(pattern, admission = admission(fakePersonaCache(scheme = scheme))) }
        val room = hosting.host(pattern, admission = admission(PersonaCache.inMemory(64, keys)))

        assertAll(
            { assertEquals(true, refused.message?.contains("other passkey origins"), "refused for the origins: ${refused.message}") },
            { assertEquals(SessionRole.Host, room.role.value) },
        )
    }

    /**
     * An ephemeral persona signs no passkey assertion, so one minted in the store's plain scheme hosts a
     * room on a store that lists passkey origins: the room compares the algorithm, not the list.
     */
    @Test
    fun anEphemeralPersonaHostsOnAStoreListingPasskeyOrigins() = runTest {
        val scheme = FakeKeyScheme(Random(92))
        val keys = fakeKeyStore(92, scheme).acceptingPasskeyOrigins(setOf(PasskeyOrigin.androidApp(ByteArray(32))))
        val persona = EphemeralPersona.mint(Random(92), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
        val room = SeamHostRoomFactory(InMemoryLoom(), backgroundScope, clock, keys, actAs = { ActAs.Ephemeral(persona) })
            .host(Pattern("ephemeral"), admission = admission(PersonaCache.inMemory(64, keys)))
        assertEquals(SessionRole.Host, room.role.value)
    }
}
