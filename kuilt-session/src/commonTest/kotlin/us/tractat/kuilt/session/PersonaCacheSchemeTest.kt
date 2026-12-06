@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.assertAll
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
}
