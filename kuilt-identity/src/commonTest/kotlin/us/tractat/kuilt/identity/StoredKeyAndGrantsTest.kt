package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The two records a store keeps, on every target: the key as a self-tested JWK, and the grants as one
 * strict record. The desktop store is the first user of both, and the Apple store reuses both. The
 * Android and browser stores keep their keys in the platform's own key store and reuse only the grants
 * record. So a provider that cannot write or read a P-256 JWK shows up here, on its own target, first.
 */
class StoredKeyAndGrantsTest {

    @Test
    fun aKeyReadsBackAsTheSameKey() = runTest {
        val key = SoftwareDeviceKey.generate()
        val read = SoftwareDeviceKey.readBack(key.encodeJwk())
        val usable = assertIs<StoredKey.Usable>(read, "a key's own JWK reads back: $read")
        val verifies = key.id.verify(MESSAGE, usable.key.sign(MESSAGE))
        assertAll(
            { assertEquals(key.id, usable.key.id, "under the same name") },
            { assertTrue(verifies, "and signing as that key") },
        )
    }

    @Test
    fun theJwkCarriesBothHalves() = runTest {
        val jwk = SoftwareDeviceKey.generate().encodeJwk().decodeToString()
        assertAll(
            *listOf("\"kty\"", "\"crv\"", "\"x\"", "\"y\"", "\"d\"").map { field ->
                { assertTrue(field in jwk, "the JWK carries $field") }
            }.toTypedArray(),
        )
    }

    /**
     * A JWK whose `d` is another key's is refused on every target — and *where* it is refused differs,
     * which is why this runs on all of them. The JDK and CryptoKit decode the pair and the self-test
     * refuses it; WebCrypto checks the pair itself on import, so there the decoder refuses it first.
     * CryptoKit is the one that made this a cross-target property: its private decoder derives the
     * public half from `d`, so a self-test against the provider's public half passed there, and only
     * `iosSimulatorArm64` saw it (#3224). [FileDeviceKeyStoreTest] pins the self-test's own reason on
     * the JVM.
     */
    @Test
    fun halvesOfDifferentKeysAreRefused() = runTest {
        val named = SoftwareDeviceKey.generate().encodeJwk().decodeToString()
        val signer = SoftwareDeviceKey.generate().encodeJwk().decodeToString()
        val d = Regex("\"d\"\\s*:\\s*\"([^\"]+)\"")
        val spliced = named.replace(
            checkNotNull(d.find(named)).groupValues[1],
            checkNotNull(d.find(signer)).groupValues[1],
        )

        val read = SoftwareDeviceKey.readBack(spliced.encodeToByteArray())

        assertIs<StoredKey.Refused>(read, "a pair whose halves belong to different keys is refused: $read")
    }

    @Test
    fun bytesThatAreNotAJwkAreRefused() = runTest {
        val whole = SoftwareDeviceKey.generate().encodeJwk()
        val refusals = listOf(ByteArray(0), byteArrayOf(1, 2, 3), whole.copyOf(whole.size / 2)).map {
            SoftwareDeviceKey.readBack(it)
        }
        assertAll(
            *refusals.map { read -> { assertIs<StoredKey.Refused>(read); Unit } }.toTypedArray(),
        )
    }

    /**
     * A fault in the provider while it signs the self-test says nothing about the stored bytes, so it
     * throws [IllegalStateException] instead of condemning the key. A store that read it as damage
     * would replace a sound key every time the provider stumbled. A cancellation the provider mints
     * while this job is alive is such a fault too, and is reported the same way rather than ending the
     * caller silently.
     */
    @Test
    fun aProviderFaultWhileSigningThrowsRatherThanRefusing() = runTest {
        val jwk = SoftwareDeviceKey.generate().encodeJwk()
        val faults = listOf<Throwable>(RuntimeException("signer unavailable"), CancellationException("minted by the provider"))
        val outcomes = faults.map { fault ->
            try {
                "returned ${SoftwareDeviceKey.readBack(jwk, sign = { _, _ -> throw fault })}"
            } catch (e: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                "threw ${e::class.simpleName}"
            }
        }
        val unfaulted = SoftwareDeviceKey.readBack(jwk)
        assertAll(
            { assertIs<StoredKey.Usable>(unfaulted, "precondition: the key itself reads back") },
            *outcomes.zip(faults).map { (outcome, fault) ->
                { assertEquals("threw IllegalStateException", outcome, "a ${fault::class.simpleName} while signing") }
            }.toTypedArray(),
        )
    }

    /**
     * A fault in the provider while it verifies the self-test says nothing about the stored bytes
     * either, so it throws rather than condemning the key (#3596). `DidKey.verify` answers `false` for
     * such a fault, which is why the self-test does not go through it: a store reads `Refused` as
     * damage and replaces the key. A cancellation the provider mints is the same fault.
     */
    @Test
    fun aProviderFaultWhileVerifyingThrowsRatherThanRefusing() = runTest {
        val key = SoftwareDeviceKey.generate()
        val jwk = key.encodeJwk()
        val faults = listOf<Throwable>(RuntimeException("verifier unavailable"), CancellationException("minted by the provider"))
        val runs = faults.map { fault ->
            val verifier = FaultingVerifier(faults = 1) { fault }
            val outcome = try {
                "returned ${SoftwareDeviceKey.readBack(jwk, verifier)}"
            } catch (e: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                "threw ${e::class.simpleName}"
            }
            Triple(fault, outcome, verifier.faulted)
        }
        val afterwards = SoftwareDeviceKey.readBack(jwk)
        assertAll(
            *runs.map { (fault, _, faulted) ->
                { assertEquals(1, faulted, "the rig fired: a ${fault::class.simpleName} reached the verify") }
            }.toTypedArray(),
            *runs.map { (fault, outcome, _) ->
                { assertEquals("threw IllegalStateException", outcome, "a ${fault::class.simpleName} while verifying") }
            }.toTypedArray(),
            { assertEquals(key.id, assertIs<StoredKey.Usable>(afterwards, "$afterwards").key.id, "the same key reads back") },
        )
    }

    /**
     * The other half of the line: a verify that runs and answers `false` is still damage. The signature
     * is the key's own with one bit of `s` flipped, so it reaches the provider on every target (a
     * spliced JWK does not on wasmJs, where the decoder refuses it first) and the provider says no.
     */
    @Test
    fun aSignatureTheProviderRefusesIsStillRefused() = runTest {
        val jwk = SoftwareDeviceKey.generate().encodeJwk()
        val verifier = FaultingVerifier(faults = 0)
        val read = SoftwareDeviceKey.readBack(jwk, verifier, sign = { privateKey, message ->
            privateKey.signatureGenerator(SHA256, ECDSA.SignatureFormat.RAW).generateSignature(message).also {
                it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
            }
        })
        assertAll(
            { assertEquals(1, verifier.calls, "the provider's verify ran") },
            { assertIs<StoredKey.Refused>(read, "and its false is damage: $read") },
        )
    }

    /**
     * A `d` that is not a P-256 scalar — zero, or the group order — is damage in the stored bytes and is
     * refused like any other, whatever the provider would do with it at signing time.
     */
    @Test
    fun aPrivatePartOutOfRangeIsRefused() = runTest {
        val jwk = SoftwareDeviceKey.generate().encodeJwk().decodeToString()
        val d = checkNotNull(Regex("\"d\"\\s*:\\s*\"([^\"]+)\"").find(jwk)).groupValues[1]
        val zero = jwk.replace(d, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        val order = jwk.replace(d, "_____wAAAAD__________7zm-q2nF56E87nKwvxjJVE")
        val reads = listOf(zero, order).map { SoftwareDeviceKey.readBack(it.encodeToByteArray()) }
        assertAll(
            *reads.map { read -> { assertIs<StoredKey.Refused>(read, "$read"); Unit } }.toTypedArray(),
        )
    }

    @Test
    fun grantsRoundTripAsOneRecord() = runTest {
        val host = DeviceKey.generate()
        val me = DeviceKey.generate().id
        val grants = listOf(
            Grant.issue(host, me, GrantScope.Room("A"), T, T + HOUR),
            Grant.issue(host, me, GrantScope.AnyRoomOfIssuer, T, Grant.NO_EXPIRY),
        )
        assertAll(
            { assertEquals(grants, StoredGrants.decode(StoredGrants.encode(grants))?.grants) },
            { assertEquals(emptyList(), StoredGrants.decode(StoredGrants.encode(emptyList()))?.grants) },
        )
    }

    /**
     * Every way a record's frame can be damaged makes the whole of it unreadable; none yields part of
     * it. A pass this build cannot read is not damage to the frame: see the next test.
     */
    @Test
    fun aDamagedGrantsRecordIsUnreadable() = runTest {
        val grant = Grant.issue(DeviceKey.generate(), DeviceKey.generate().id, GrantScope.AnyRoomOfIssuer, T, T + HOUR)
        val record = StoredGrants.encode(listOf(grant))
        val wrongVersion = record.copyOf().also { it[0] = 2 }
        val truncated = record.copyOf(record.size - 1)
        val trailing = record + byteArrayOf(0)
        // Byte 6 is the low byte of the grant's own tag length (after the version byte and the 4-byte
        // record length): the record frames it intact, and the grant inside no longer decodes. A flipped
        // signature byte would not do — that grant still decodes, and only its signature check fails.
        val garbledHeader = record.copyOf().also { it[6] = (it[6] + 1).toByte() }
        // Framed intact and a whole layout, but another statement's: not a pass at all.
        val notAGrant = record + framed(Layout.encode("kuilt/challenge", 1, listOf(byteArrayOf(1))) + ByteArray(Layout.SIGNATURE_SIZE))
        assertAll(
            { assertEquals(listOf(grant), StoredGrants.decode(record)?.grants, "precondition: the undamaged record reads") },
            { assertNull(StoredGrants.decode(ByteArray(0)), "empty") },
            { assertNull(StoredGrants.decode(wrongVersion), "another version") },
            { assertNull(StoredGrants.decode(truncated), "a length running past the end") },
            { assertNull(StoredGrants.decode(trailing), "bytes left over") },
            { assertNull(StoredGrants.decode(garbledHeader), "an element whose kuilt/grant header is garbled") },
            { assertNull(StoredGrants.decode(notAGrant), "an element with another statement's tag") },
        )
    }

    /**
     * A record a newer build wrote can hold a pass this build cannot read: a later `kuilt/grant`
     * version, or a v2 arm added after this build. This build keeps the passes it can read and skips
     * the rest, rather than losing every pass because of one. The skip has to be in the build that
     * ships first, since that is the build that will meet the newer pass.
     */
    @Test
    fun aGrantThisBuildCannotReadIsSkippedAndTheRestRead() = runTest {
        val host = DeviceKey.generate()
        val v1 = Grant.issue(host, DeviceKey.generate().id, GrantScope.AnyRoomOfIssuer, T, T + HOUR)
        val v3 = Layout.encode("kuilt/grant", 3, listOf(byteArrayOf(0x07), byteArrayOf(0x07, 0x07))) + ByteArray(Layout.SIGNATURE_SIZE)
        val newArm = futureV2Arm(host)
        val record = StoredGrants.encode(listOf(v1))
        val withV3 = record + framed(v3)
        val withNewArm = record + framed(newArm)
        assertAll(
            { assertEquals(1, v1.wire[2 + 11].toInt(), "precondition: the readable pass is a v1 one") },
            { assertNull(Grant.decode(v3), "precondition: this build cannot read the v3 pass") },
            { assertNull(Grant.decode(newArm), "precondition: nor the v2 pass with a later subject arm") },
            { assertEquals(listOf(v1), StoredGrants.decode(withV3)?.grants, "a later version is skipped") },
            { assertEquals(listOf(v1), StoredGrants.decode(withNewArm)?.grants, "a later v2 arm is skipped") },
        )
    }

    /**
     * A pass this build skipped is still in the record after it keeps another: a store writes the
     * skipped bytes back as they were, so the newer build that wrote them finds them again.
     */
    @Test
    fun keepingAGrantCarriesTheOnesThisBuildCannotRead() = runTest {
        val host = DeviceKey.generate()
        val me = DeviceKey.generate().id
        val held = Grant.issue(host, me, GrantScope.Room("A"), T, T + HOUR)
        val added = Grant.issue(host, me, GrantScope.Room("B"), T, T + HOUR)
        val newArm = futureV2Arm(host)
        val read = assertNotNull(StoredGrants.decode(StoredGrants.encode(listOf(held)) + framed(newArm)))
        val kept = read.keeping(added, T, fresh = false)
        val reread = assertNotNull(StoredGrants.decode(kept.encode()), "the record written back reads")
        val ignored = read.keeping(held, T, fresh = false)
        assertAll(
            { assertEquals(1, read.unreadCount, "precondition: one pass was skipped") },
            { assertEquals(listOf(held, added), reread.grants, "the readable passes, with the one kept") },
            { assertEquals(1, reread.unreadCount, "the skipped pass is still in the record") },
            { assertTrue(newArm.toHexString() in kept.encode().toHexString(), "byte for byte") },
            { assertSame(read, ignored, "a grant the rule ignores leaves the record as it was, so nothing is written") },
        )
    }

    /**
     * Keeping a pass drops the readable passes that have run out (#4044) and carries the one this build
     * cannot read, whose expiry it cannot read either: the newer build that wrote it judges it. The
     * fresh path ([DeviceKeyStore.keepFreshGrant]) drops the same way, and a pass the rule ignores drops
     * nothing, so the store writes nothing. A pass that replaces the one in its slot drops too: a newer
     * one, and a fresh one replacing a held pass post-dated past it.
     */
    @Test
    fun keepingAGrantDropsTheOnesRunOutButCarriesTheOnesThisBuildCannotRead() = runTest {
        val host = DeviceKey.generate()
        val me = DeviceKey.generate().id
        val now = T + 10 * HOUR
        val runOut = Grant.issue(host, me, GrantScope.Room("A"), T, T + HOUR)
        val live = Grant.issue(host, me, GrantScope.Room("B"), T, now + HOUR)
        val added = Grant.issue(host, me, GrantScope.Room("C"), now, now + HOUR)
        val newArm = futureV2Arm(host)
        val read = assertNotNull(StoredGrants.decode(StoredGrants.encode(listOf(runOut, live)) + framed(newArm)))
        val kept = read.keeping(added, now, fresh = false)
        val keptFresh = read.keeping(added, now, fresh = true)
        val reread = assertNotNull(StoredGrants.decode(kept.encode()), "the record written back reads")
        val ignored = read.keeping(Grant.issue(host, me, GrantScope.Room("B"), T - 1, now + HOUR), now, fresh = false)
        val newer = Grant.issue(host, me, GrantScope.Room("B"), T + 1, now + HOUR)
        val replaced = read.keeping(newer, now, fresh = false)
        val postDated = Grant.issue(host, me, GrantScope.Room("B"), now + HOUR, now + 2 * HOUR)
        val heldPostDated = assertNotNull(StoredGrants.decode(StoredGrants.encode(listOf(runOut, postDated))))
        val freshPass = Grant.issue(host, me, GrantScope.Room("B"), now, now + HOUR)
        val replacedFresh = heldPostDated.keeping(freshPass, now, fresh = true)
        assertAll(
            { assertEquals(listOf(runOut, live), read.grants, "precondition: both readable passes are held") },
            { assertEquals(1, read.unreadCount, "precondition: one pass was skipped") },
            { assertEquals(listOf(live, added), reread.grants, "the pass run out is dropped; the live one stays beside the new one") },
            { assertEquals(listOf(live, added), keptFresh.grants, "and the fresh path drops it too") },
            { assertEquals(1, reread.unreadCount, "the pass this build cannot read is still carried") },
            { assertTrue(newArm.toHexString() in kept.encode().toHexString(), "byte for byte") },
            { assertSame(read, ignored, "a grant the rule ignores drops nothing, so nothing is written") },
            { assertEquals(listOf(newer), replaced.grants, "a newer pass replaces the live one in its slot, and the pass run out is dropped") },
            { assertEquals(1, replaced.unreadCount, "and the unread pass is still carried") },
            { assertEquals(listOf(runOut, postDated), heldPostDated.grants, "precondition: the post-dated pass is held beside the one run out") },
            { assertEquals(listOf(freshPass), replacedFresh.grants, "a fresh pass replaces the post-dated one, and the pass run out is dropped") },
        )
    }

    /**
     * Two personas' passes from one host into one room sit side by side in the record, and survive the
     * round trip, rather than the second replacing the first: the record keeps the newest pass per
     * issuer, scope and subject. A newer pass to the same persona still replaces its own.
     */
    @Test
    fun twoPersonasPassesFromOneHostDoNotOverwrite() = runTest {
        val host = DeviceKey.generate()
        suspend fun pass(persona: PersonaId, at: Long) = Grant.issue(
            host, GrantAuthority.Key(host.id), GrantSubject.Persona(persona), GrantScope.Room("A"), at, at + HOUR,
        )
        val work = pass(WORK, T)
        val home = pass(HOME, T + 1)
        val workRenewed = pass(WORK, T + 2)
        val kept = StoredGrants.EMPTY.keeping(work, T, fresh = false).keeping(home, T, fresh = false)
        val reread = assertNotNull(StoredGrants.decode(kept.encode()))
        val renewed = reread.keeping(workRenewed, T, fresh = false)
        assertAll(
            { assertEquals(listOf(work, home), reread.grants, "both personas' passes are kept and read back") },
            { assertEquals(listOf(workRenewed, home), renewed.grants, "a newer pass to one persona replaces only its own") },
        )
    }

    /**
     * What a forget keeping a persona leaves of a record (#4309): every pass that names the persona or
     * one of its keys, but none that also names the device key being erased, in any of the three places
     * a pass can name it, and none this build cannot read, since what that names cannot be read. A
     * device key that does not read back keeps no pass; a device key that is not kept keeps all of them.
     */
    @Test
    fun aForgetKeepingAPersonaKeepsItsPassesButNoneNamingTheDeviceKeyOrUnread() = runTest {
        val host = DeviceKey.generate()
        val device = DeviceKey.generate()
        val worksKey = DeviceKey.generate()
        suspend fun pass(signer: DeviceKey, issuer: GrantAuthority, subject: GrantSubject) =
            Grant.issue(signer, issuer, subject, GrantScope.AnyRoomOfIssuer, T, T + HOUR)
        val toWork = pass(host, GrantAuthority.Key(host.id), GrantSubject.Persona(WORK))
        val toWorksKey = pass(host, GrantAuthority.Key(host.id), GrantSubject.Key(worksKey.id))
        val byWorksKey = pass(worksKey, GrantAuthority.Key(worksKey.id), GrantSubject.Key(host.id))
        val toDeviceAsWork = pass(worksKey, GrantAuthority.Persona(WORK, worksKey.id), GrantSubject.Key(device.id))
        val byDeviceToWork = pass(device, GrantAuthority.Key(device.id), GrantSubject.Persona(WORK))
        val byDeviceAsWork = pass(device, GrantAuthority.Persona(WORK, device.id), GrantSubject.Key(host.id))
        val toHome = pass(host, GrantAuthority.Key(host.id), GrantSubject.Persona(HOME))
        val held = listOf(toWork, toWorksKey, byWorksKey, toDeviceAsWork, byDeviceToWork, byDeviceAsWork, toHome)
        val read = assertNotNull(StoredGrants.decode(StoredGrants.encode(held) + framed(futureV2Arm(host))))
        val keep = setOf(KeptPersona(WORK, emptySet(), setOf(worksKey.id)))

        val kept = read.keptThrough(keep, ErasedDeviceKey.Known(device.id))
        val reread = assertNotNull(StoredGrants.decode(kept.encode()), "the record written back reads")
        assertAll(
            { assertEquals(1, read.unreadCount, "precondition: one pass this build cannot read was held") },
            { assertEquals(listOf(toWork, toWorksKey, byWorksKey), reread.grants, "the persona's passes stay, but none naming the device key") },
            { assertEquals(0, reread.unreadCount, "the pass this build cannot read goes") },
            { assertEquals(emptyList(), read.keptThrough(keep, ErasedDeviceKey.Unreadable).grants, "a device key that does not read back keeps no pass") },
            {
                assertEquals(
                    listOf(toWork, toWorksKey, byWorksKey, toDeviceAsWork, byDeviceToWork, byDeviceAsWork),
                    read.keptThrough(keep, ErasedDeviceKey.None).grants,
                    "with no device key kept, every pass naming the persona stays",
                )
            },
            { assertTrue(read.keptThrough(emptySet(), ErasedDeviceKey.Known(device.id)).isEmpty, "keeping no persona keeps nothing") },
        )
    }

    /** A v2 grant whose subject arm, `0x03`, is one this build does not know: bytes only a newer build writes. */
    private fun futureV2Arm(host: DeviceKey): ByteArray {
        val fields = listOf(
            byteArrayOf(0x01) + host.id.compressedPoint(),
            byteArrayOf(0x03, 0x2a),
            byteArrayOf(0x02),
            ByteArray(8),
            ByteArray(8).also { it[7] = 1 },
            ByteArray(Grant.ID_SIZE),
            byteArrayOf(),
        )
        val layout = Layout.encode("kuilt/grant", 2, fields)
        return layout + ByteArray(Layout.SIGNATURE_SIZE)
    }

    /** [wire] as one element of a grants record: its 4-byte big-endian length, then its bytes. */
    private fun framed(wire: ByteArray): ByteArray = ByteArray(4) { (wire.size ushr (8 * (3 - it))).toByte() } + wire

    private companion object {
        const val T = 1_700_000_000_000L
        const val HOUR = 3_600_000L
        val MESSAGE = "signed by a read-back key".encodeToByteArray()
        val WORK = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 0x11 }))
        val HOME = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 0x22 }))
    }
}
