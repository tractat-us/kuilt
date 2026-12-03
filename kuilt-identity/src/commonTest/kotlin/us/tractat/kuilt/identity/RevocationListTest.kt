package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The host's record of which devices it has revoked, and from when: one cutoff per subject. */
class RevocationListTest {
    @Test
    fun unrevokedSubjectHasNoCutoff() = runTest {
        val list = RevocationList.inMemory()
        assertNull(list.notBefore(DeviceKey.generate().id))
    }

    @Test
    fun revokeRecordsTheCutoff() = runTest {
        val list = RevocationList.inMemory()
        val phone = DeviceKey.generate().id
        list.revoke(phone, notBefore = 1_000)
        assertEquals(1_000L, list.notBefore(phone))
    }

    @Test
    fun revokeIsMonotone() = runTest {
        // A clock that moves backwards, or a replayed revoke, must never un-revoke anyone: the
        // cutoff only ever moves later.
        val list = RevocationList.inMemory()
        val phone = DeviceKey.generate().id
        list.revoke(phone, notBefore = 1_000)
        val afterFirst = list.notBefore(phone)
        list.revoke(phone, notBefore = 500)
        val afterEarlier = list.notBefore(phone)
        list.revoke(phone, notBefore = 2_000)
        val afterLater = list.notBefore(phone)
        assertAll(
            { assertEquals(1_000L, afterFirst, "the first cutoff is recorded") },
            { assertEquals(1_000L, afterEarlier, "an earlier cutoff is ignored") },
            { assertEquals(2_000L, afterLater, "a later cutoff replaces it") },
        )
    }

    @Test
    fun subjectsAreIndependent() = runTest {
        val list = RevocationList.inMemory()
        val phone = DeviceKey.generate().id
        val laptop = DeviceKey.generate().id
        val tablet = DeviceKey.generate().id
        list.revoke(phone, notBefore = 1_000)
        list.revoke(laptop, notBefore = 3_000)
        assertAll(
            { assertEquals(1_000L, list.notBefore(phone)) },
            { assertEquals(3_000L, list.notBefore(laptop)) },
            { assertNull(list.notBefore(tablet)) },
        )
    }

    @Test
    fun listsAreIndependent() = runTest {
        // `inMemory` makes a fresh list each call, never a shared one.
        val first = RevocationList.inMemory()
        val second = RevocationList.inMemory()
        val phone = DeviceKey.generate().id
        first.revoke(phone, notBefore = 1_000)
        assertNull(second.notBefore(phone))
    }

    @Test
    fun revokingAPersonaCutsOffItsPasses() = runTest {
        // A pass to a persona names the person's face, not a device, so the cutoff is the persona's.
        // This checks what the list records; GrantTrust reads a persona's cutoff from task 4.3 on.
        val list = RevocationList.inMemory()
        val host = DeviceKey.generate()
        val issuedAt = 1_700_000_000_000L
        val pass = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(ALICE), GrantScope.AnyRoomOfIssuer, issuedAt, Grant.NO_EXPIRY)
        val before = list.notBefore(pass.subject)
        list.revoke(pass.subject, notBefore = issuedAt + 1)
        val cutoff = assertNotNull(list.notBefore(pass.subject), "the persona has a cutoff")
        assertAll(
            { assertNull(before, "rig: the persona was not revoked before") },
            { assertEquals(GrantSubject.Persona(ALICE), pass.subject, "rig: the pass names the persona") },
            { assertTrue(pass.issuedAt < cutoff, "a pass issued before the cutoff is revoked") },
            { assertEquals(issuedAt + 1, list.notBefore(GrantSubject.Persona(ALICE)), "any copy of the subject finds it") },
            { assertNull(list.notBefore(GrantSubject.Persona(BOB)), "another persona is untouched") },
        )
    }

    @Test
    fun keyAndPersonaCutoffsAreIndependent() = runTest {
        // A key and a persona are different subjects even when the key is one of the persona's own:
        // revoking one leaves the other's passes alone, in both directions.
        val list = RevocationList.inMemory()
        val phone = DeviceKey.generate().id
        val laptop = DeviceKey.generate().id
        list.revoke(GrantSubject.Key(phone), notBefore = 1_000)
        list.revoke(GrantSubject.Persona(ALICE), notBefore = 3_000)
        assertAll(
            { assertEquals(1_000L, list.notBefore(GrantSubject.Key(phone))) },
            { assertEquals(1_000L, list.notBefore(phone), "the key form reads the key arm") },
            { assertEquals(3_000L, list.notBefore(GrantSubject.Persona(ALICE))) },
            { assertNull(list.notBefore(GrantSubject.Persona(BOB))) },
            { assertNull(list.notBefore(laptop)) },
        )
    }

    @Test
    fun monotoneForPersonaSubjects() = runTest {
        // The same rule as for a key: an earlier cutoff for a persona never un-revokes a pass.
        val list = RevocationList.inMemory()
        val alice = GrantSubject.Persona(ALICE)
        list.revoke(alice, notBefore = 1_000)
        val afterFirst = list.notBefore(alice)
        list.revoke(alice, notBefore = 500)
        val afterEarlier = list.notBefore(alice)
        list.revoke(alice, notBefore = 2_000)
        val afterLater = list.notBefore(alice)
        assertAll(
            { assertEquals(1_000L, afterFirst, "the first cutoff is recorded") },
            { assertEquals(1_000L, afterEarlier, "an earlier cutoff is ignored") },
            { assertEquals(2_000L, afterLater, "a later cutoff replaces it") },
        )
    }

    private companion object {
        /** Two personas named by hand-picked inception hashes: the list compares names and nothing else. */
        val ALICE = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 0xa0.toByte() }))
        val BOB = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 0xb0.toByte() }))
    }
}
