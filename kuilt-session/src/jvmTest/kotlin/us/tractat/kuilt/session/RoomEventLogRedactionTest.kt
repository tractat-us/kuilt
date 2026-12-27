@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The `room.event` lines a real room logs name a seat, never the player in it (#4566). The exact text
 * of each event is pinned in `MembershipEventTextTest`; this reads the log itself, which needs Logback
 * and so is a `jvmTest`.
 */
class RoomEventLogRedactionTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }

    /**
     * A host and two players acting as personas, so each player's device logs the other's `Joined`.
     * A member's `sessionId` is not looked for: a room sends its peer id there, which the line names
     * on purpose. No principal or `actingFor` either, since this fabric attests nobody.
     */
    @Test
    fun aRealJoinedLineNamesNoPlayer() = runTest {
        val (roster, lines) = capturingKuiltLogs {
            val loom = InMemoryLoom()
            val host = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(80), actAs = { ActAs.Device })
                .host(Pattern("HostA"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            val bob = joinAsPersona(loom, device = 81, name = "Bob-the-display-name")
            val cat = joinAsPersona(loom, device = 82, name = "Cat-the-display-name")
            val seen = host.roster.first { it.size == 2 }
            bob.roster.first { members -> members.any { it.identity.displayName == "Cat-the-display-name" } }
            cat.leave()
            bob.leave()
            host.leave()
            seen
        }
        val joined = lines.filter { it.startsWith("room.event ") && " Joined(" in it }
        val events = lines.filter { it.startsWith("room.event ") }
        val naming = roster.flatMap {
            listOf(it.identity.displayName, assertNotNull(it.identity.deviceId), it.key.value, assertNotNull(it.persona).value)
        }
        assertAll(
            { assertEquals(8, naming.toSet().size, "the rig: two players, four values each") },
            *roster.map { member ->
                {
                    assertTrue(
                        joined.count { "Member(id=${member.id}, " in it } >= 2,
                        "the rig: the host and the other player each logged ${member.id} joining: $joined",
                    )
                }
            }.toTypedArray(),
            { assertEquals(emptyList(), events.filter { line -> naming.any { it in line } }, "room.event lines naming a player") },
        )
    }

    /** A variant added without its text pinned reds here, by name. */
    @Test
    fun everyVariantHasItsTextPinned() {
        val variants = MembershipEvent::class.java.declaredClasses
            .filter { MembershipEvent::class.java.isAssignableFrom(it) }
            .map { it.simpleName }
            .toSet()
        assertAll(
            { assertTrue("Joined" in variants, "the rig: the variants were found: $variants") },
            { assertEquals(variants, membershipEventTexts().map { (event, _) -> event::class.java.simpleName }.toSet()) },
        )
    }

    private suspend fun TestScope.joinAsPersona(loom: InMemoryLoom, device: Int, name: String): Room {
        val store = fakeKeyStore(device)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val persona = personas.mint(Random(device))
        return SeamRoomFactory(
            loom,
            backgroundScope,
            clock,
            store,
            actAs = { ActAs.Persona(persona, personas) },
            deviceId = { "unused" },
        ).join(InMemoryTag("HostA"), memberName = name)
    }
}
