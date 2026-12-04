@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A joiner's roster name comes from its own [SeamRoom] member name, NOT the discovered
 * session name — the #1177 fix.
 */
class SeamRoomMemberNameTest {

    @Test
    fun `joiner appears under its own memberName not the session name`() = runTest {
        val loom = InMemoryLoom()
        val clock = { kotlin.time.Instant.fromEpochMilliseconds(0L) }
        val host = SeamRoomFactory(loom, backgroundScope, clock = clock, deviceKeyStore = fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "device-0" })
            .host(Pattern(sessionName = "Alice's game"), memberName = "Alice", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        // Joiner discovers the session ("Alice's game") but names itself "Bob".
        val joiner = SeamRoomFactory(loom, backgroundScope, clock = clock, deviceKeyStore = fakeKeyStore(1), actAs = { ActAs.Device }, deviceId = { "device-1" })
            .join(InMemoryTag("Alice's game"), memberName = "Bob")

        val hostRoster = host.roster.first { it.size == 1 }      // the admitted joiner
        val joinerRoster = joiner.roster.first { it.isNotEmpty() } // the host
        assertAll(
            { assertEquals("Bob", hostRoster.single().identity.displayName) },
            { assertEquals("Alice", joinerRoster.single().identity.displayName) },
        )
    }
}
