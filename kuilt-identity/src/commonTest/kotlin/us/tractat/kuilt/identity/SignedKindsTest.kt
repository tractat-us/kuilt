@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * No signed statement can be read as another kind (#4425, #4426). One device key signs one of every kind this
 * module has, so nothing but the bytes keeps them apart: each reads, and verifies, only as itself.
 *
 * A new kind, or a new version of one, belongs in [kinds]. A [Delegation] is not there: it shares
 * a [Grant]'s tag and version on purpose, and `DelegationTest` holds the two apart.
 */
class SignedKindsTest {
    @Test
    fun eachKindReadsOnlyAsItself() = runTest {
        val kinds = kinds(DeviceKey.generate())
        val readAs = kinds.associate { signed -> signed.name to kinds.filter { it.accepts(signed.wire) }.map { it.name } }
        assertEquals(kinds.associate { it.name to listOf(it.name) }, readAs)
    }

    /**
     * Nor can its bytes be dressed as another kind: with its tag and version replaced by any other's, every
     * other byte and the signature kept, nothing accepts it.
     */
    @Test
    fun aStatementUnderAnotherKindsTagIsRefused() = runTest {
        val kinds = kinds(DeviceKey.generate())
        val dressed = kinds.flatMap { signed -> kinds.filter { it !== signed }.map { other -> Triple(signed, other, other.header + signed.wire.drop(signed.header.size)) } }
        val accepted = dressed.flatMap { (signed, other, wire) -> kinds.filter { it.accepts(wire.toByteArray()) }.map { "${signed.name} dressed as ${other.name} is read as ${it.name}" } }
        val undressed = kinds.filterNot { it.accepts((it.header + it.wire.drop(it.header.size)).toByteArray()) }.map { it.name }
        assertAll(
            { assertEquals(kinds.size * (kinds.size - 1), dressed.size, "rig: every ordered pair") },
            { assertEquals(emptyList(), undressed, "the control: under its own tag, put back the same way, each is accepted") },
            { assertEquals(emptyList(), accepted) },
        )
    }

    /** What a signature covers opens with the tag and version, and no two kinds open alike. */
    @Test
    fun noTwoKindsAreSignedUnderOneHeader() = runTest {
        val kinds = kinds(DeviceKey.generate())
        val shared = kinds.groupBy({ it.header.toByteArray().toHexString() }, { it.name }).values.filter { it.size > 1 }
        assertAll(
            { assertEquals(emptyList(), shared) },
            { assertEquals("0013" + "6b75696c742f6d656d6265722d6e6f74696365" + "01", kinds.single { it.name == "notice" }.header.toByteArray().toHexString(), "rig: a header is the tag and the version") },
        )
    }

    /** One signed statement, and whether some bytes are a good one of its kind. */
    private class Kind(val name: String, val wire: ByteArray, private val verdict: suspend (ByteArray) -> Boolean?) {
        /** `u16` tag length, tag, version. */
        val header: List<Byte> = wire.take(Layout.U16_SIZE + Layout.u16At(wire, 0) + 1)

        /** Read and signed, by whichever key it names: here always the one that signed them all. */
        suspend fun accepts(bytes: ByteArray): Boolean = verdict(bytes) == true
    }

    private suspend fun kinds(key: DeviceKey): List<Kind> {
        val scheme = KeyScheme.P256
        val joinerNonce = countingBytes(0x20, 16)
        val hostNonce = countingBytes(0x30, 16)
        val person = PersonaId.of(StatementHash(countingBytes(0x40, 32)))
        val inception = Inception.incept(
            key.asStatementSigner(),
            PersonaSealingKey(GENERATOR_COMPRESSED_HEX.hexToByteArray()),
            recoveryCommitments = emptyList(),
            salt = countingBytes(0, Inception.SALT_SIZE),
        )
        return listOf(
            Kind("notice", HostMemberNotice.sign(key, "room", ADMISSION, "bob", 1, HostMemberNotice.News.Left).wire) {
                HostMemberNotice.decode(it)?.isSignedByHost(scheme)
            },
            Kind("goodbye", MemberGoodbye.sign(key, "room", key.id, joinerNonce, ADMISSION).wire) {
                MemberGoodbye.decode(it)?.isSignedByMember(scheme)
            },
            Kind("roster entry 2", HostRosterEntryV2.sign(key, "room", "bob", key.id, null, "Bob", "s-1", null, false, null, ADMISSION, null).wire) {
                HostRosterEntryV2.decode(it)?.isSignedByHost(scheme)
            },
            Kind(
                "welcome 3",
                HostWelcomeV3.sign(key, "room", key.id, null, null, joinerNonce, hostNonce, ADMISSION, null, null, null, 9, listOf(LiveAdmission(2, 0)), "Hal", "h-1").wire,
            ) { HostWelcomeV3.decode(it)?.isSignedByHost(scheme) },
            Kind("roster entry 1", HostRosterEntry.sign(key, "room", "bob", key.id, null, "Bob", "s-1", null, false, null).wire) {
                HostRosterEntry.decode(it)?.isSignedByHost(scheme)
            },
            Kind("welcome 2", HostWelcome.sign(key, "room", key.id, null, null, joinerNonce, hostNonce, "m1", null, null, null).wire) {
                HostWelcome.decode(it)?.isSignedByHost(scheme)
            },
            Kind("challenge", Challenge.signV2(key, null, "room", null, "host", "bob", joinerNonce, hostNonce).wire) {
                Challenge.decode(it)?.isSignedByHost(scheme)
            },
            Kind("proof", AdmissionProof.signV2(key, null, "room", key.id, null, "host", "bob", null, hostNonce).wire) {
                AdmissionProof.decode(it)?.isSignedBy(key.id, scheme)
            },
            Kind("device proof", DeviceProof.sign(key, "aud", "res", hostNonce).wire) { DeviceProof.decode(it)?.isSignedBySubject(scheme) },
            Kind("grant", Grant.issue(key, key.id, GrantScope.Room("room"), issuedAt = 1, notAfter = 2).wire) { Grant.decode(it)?.isSignedByIssuer(scheme) },
            Kind("revocations", PublishedRevocations.issue(key, GrantAuthority.Persona(person, key.id), emptyMap()).wire) {
                PublishedRevocations.decode(it)?.isSignedByIssuer(scheme)
            },
            Kind("presence", PresenceStatement.sign(key, "scope", counter = 1, leaseMillis = 1_000, value = byteArrayOf(1)).wire) {
                PresenceStatement.decode(it)?.isSignedByAuthor(scheme)
            },
            Kind("persona statement", inception.wire) { PersonaStatement.decode(it)?.verifiedSigners(scheme)?.contains(key.id) },
        )
    }
}
