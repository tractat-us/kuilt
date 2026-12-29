package us.tractat.kuilt.identity

import android.security.keystore.BackendBusyException
import android.security.keystore.KeyPermanentlyInvalidatedException
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.slf4j.LoggerFactory
import us.tractat.kuilt.store.FileChannelDurableStore
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.ProviderException
import java.security.PublicKey
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the Android Keystore store promises beyond the shared contract
 * ([AndroidKeystoreDeviceKeyStoreConformanceTest], which runs Android 13 and later only): the DER-to-raw
 * conversion, Decided 29's rule for which Keystore failure replaces the key on each Android version, the
 * failed-launch count below 13, the half-made and foreign entries a Keystore can hold, and the one-line
 * default's directory. Under Robolectric, so the Keystore exceptions are the framework's own classes.
 *
 * Like the conformance test, it runs over [FakeKeystore], never the real Keystore.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidKeystoreDeviceKeyStoreTest {

    // ── DER → raw r ‖ s ─────────────────────────────────────────────────────

    /**
     * DER writes `r` and `s` in as few bytes as they need, plus `0x00` when the top bit is set, so they
     * arrive as 1 to 33 bytes. The raw form is always 32 + 32, left-padded: hand-built vectors with a
     * one-byte `r`, a 33-byte `s` (top bit set), and a 31-byte `r` whose padding is one zero byte.
     */
    @Test
    fun derToRawIsLeftPaddedAndFixedWidth() {
        val highS = byteArrayOf(0x80.toByte()) + ByteArray(31) { 0x11 }
        val oneByteR = derSequence(integer(byteArrayOf(0x01)), integer(byteArrayOf(0x00) + highS))
        val shortR = ByteArray(31) { 0x7F }
        val thirtyOneByteR = derSequence(integer(shortR), integer(ByteArray(32) { 0x22 }))

        val first = derSignatureToRaw(oneByteR)
        val second = derSignatureToRaw(thirtyOneByteR)

        assertAll(
            { assertContentEquals(ByteArray(31) + byteArrayOf(0x01) + highS, first, "a one-byte r is padded to 32, and s loses DER's sign byte") },
            { assertContentEquals(byteArrayOf(0x00) + shortR + ByteArray(32) { 0x22 }, second, "a 31-byte r gains one leading zero") },
            { assertEquals(64, first?.size, "always 64 bytes") },
        )
    }

    /** What is not an `ECDSA-Sig-Value` with two positive integers of at most 32 bytes is refused, not reshaped. */
    @Test
    fun derToRawRefusesWhatIsNotAP256Signature() {
        val fine = integer(byteArrayOf(0x05))
        assertAll(
            { assertNotNull(derSignatureToRaw(derSequence(fine, fine)), "control: a well-formed pair converts") },
            { assertNull(derSignatureToRaw(derSequence(integer(byteArrayOf(0x00)), fine)), "r = 0") },
            { assertNull(derSignatureToRaw(derSequence(fine, integer(byteArrayOf(0xFF.toByte())))), "a negative s") },
            { assertNull(derSignatureToRaw(derSequence(integer(byteArrayOf(0x01) + ByteArray(32)), fine)), "an r of 33 magnitude bytes") },
            { assertNull(derSignatureToRaw(byteArrayOf(0x30, 0x06, 0x02, 0x01)), "truncated") },
            { assertNull(derSignatureToRaw(byteArrayOf(1, 2, 3)), "not DER at all") },
        )
    }

    /**
     * JCA's own DER signatures, converted, verify under the key's name — and a flipped bit does not.
     * 64 signatures, so a short `r` or `s` is likely (not certain) among them; the vectors above are
     * the deterministic half.
     */
    @Test
    fun jcaSignaturesConvertedToRawVerify() = runTest {
        val pair = FakeKeystore.newPair()
        val name = independentNameOf(pair.public)
        val messages = List(64) { "message $it".encodeToByteArray() }
        val raws = messages.map { message ->
            val der = Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initSign(pair.private)
                update(message)
                sign()
            }
            checkNotNull(derSignatureToRaw(der)) { "JCA's DER converts" }
        }
        val verified = messages.zip(raws).count { (message, raw) -> name.verify(message, raw) }
        val flipped = raws[0].copyOf().also { it[63] = (it[63].toInt() xor 1).toByte() }
        val flippedVerifies = name.verify(messages[0], flipped)
        assertAll(
            { assertEquals(messages.size, verified, "every converted signature verifies") },
            { assertFalse(flippedVerifies, "negative control: a flipped bit does not") },
        )
    }

    /** The store names a Keystore key exactly as the platform provider names its public half. */
    @Test
    fun nameIsTheCertificatesPublicHalf() = runTest {
        val pairs = List(16) { FakeKeystore.newPair() }
        var mismatches = 0
        for (pair in pairs) if (nameOf(pair.public) != independentNameOf(pair.public)) mismatches++
        assertAll(
            { assertEquals(0, mismatches, "the store's name agrees with the provider's, for both y parities") },
            { assertNull(nameOf(FakeKeystore.newPair("secp384r1").public), "a P-384 key has no P-256 name") },
        )
    }

    // ── Decided 29: whose failure it is ──────────────────────────────────────

    /**
     * On Android 13 and later, the failures the Keystore calls its own keep the key: the transient ones,
     * and `LOCKED`, which waits for the user. AOSP flags every transient code a system error as well
     * (`SECURE_HW_BUSY`), and `KM_ERROR_DEVICE_LOCKED` is a system error and a wait for the user both, so
     * these rows also pin that the transient and user arms are read first: the system-error flag alone
     * keeps nothing (#3761).
     */
    @Test
    fun onAndroid13WhatTheKeystoreCallsItsOwnTroubleKeepsTheKey() {
        val busy = AospKeystore.keystoreException(AospKeystore.SECURE_HW_BUSY)
        val locked = AospKeystore.keystoreException(AospKeystore.LOCKED)
        val deviceLocked = AospKeystore.keystoreException(AospKeystore.DEVICE_LOCKED)
        assertAll(
            { assertTrue(busy.isTransientFailure && busy.isSystemError, "precondition: SECURE_HW_BUSY is transient and a system error") },
            { assertTrue(locked.requiresUserAuthentication() && !locked.isSystemError && !locked.isTransientFailure, "precondition: LOCKED only waits for the user") },
            {
                assertTrue(
                    deviceLocked.requiresUserAuthentication() && deviceLocked.isSystemError && !deviceLocked.isTransientFailure,
                    "precondition: KM_ERROR_DEVICE_LOCKED waits for the user and is a system error",
                )
            },
            { assertIs<FailureVerdict.Keep>(judge(thrown(AospKeystore.signFailure(AospKeystore.SECURE_HW_BUSY)), 33), "SECURE_HW_BUSY while signing") },
            { assertIs<FailureVerdict.Keep>(judge(thrown(AospKeystore.loadFailure(AospKeystore.SECURE_HW_BUSY)), 33), "SECURE_HW_BUSY while loading") },
            { assertIs<FailureVerdict.Keep>(judge(thrown(AospKeystore.loadFailure(AospKeystore.LOCKED)), 33), "LOCKED while loading") },
            { assertIs<FailureVerdict.Keep>(judge(thrown(AospKeystore.signFailure(AospKeystore.DEVICE_LOCKED)), 33), "KM_ERROR_DEVICE_LOCKED while signing") },
        )
    }

    /**
     * On Android 13 and later a system error alone is of unknown cause (#3761). `isSystemError()` says the
     * fault is the Keystore's rather than the key's, but keystore2 answers `SYSTEM_ERROR` for a corrupted
     * blob-metadata row too (measured on Android 14, #3742), and damaged metadata should be replaced, not
     * kept. So it waits out the hour like any failure of unknown cause. `isTransientFailure()` is `false`
     * for both codes here, which is why that predicate is checked as a precondition rather than assumed.
     */
    @Test
    fun onAndroid13ASystemErrorAloneIsOfUnknownCause() {
        val systemError = AospKeystore.keystoreException(AospKeystore.SYSTEM_ERROR)
        val unknownError = AospKeystore.keystoreException(AospKeystore.UNKNOWN_ERROR)
        assertAll(
            {
                assertTrue(
                    systemError.isSystemError && !systemError.isTransientFailure && !systemError.requiresUserAuthentication(),
                    "precondition: SYSTEM_ERROR is a system error and nothing else",
                )
            },
            {
                assertTrue(
                    unknownError.isSystemError && !unknownError.isTransientFailure && !unknownError.requiresUserAuthentication(),
                    "precondition: KM_ERROR_UNKNOWN_ERROR is a system error and nothing else",
                )
            },
            { assertIs<FailureVerdict.Unknown>(judge(thrown(AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR)), 33), "SYSTEM_ERROR while loading") },
            { assertIs<FailureVerdict.Unknown>(judge(thrown(AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR)), 33), "SYSTEM_ERROR while signing") },
            {
                assertIs<FailureVerdict.Unknown>(
                    judge(thrown(AospKeystore.signFailure(AospKeystore.UNKNOWN_ERROR)), 33),
                    "KM_ERROR_UNKNOWN_ERROR: code 10, flagged a system error",
                )
            },
        )
    }

    /** On Android 13 and later, what the Keystore blames on the key replaces it — each code read by name. */
    @Test
    fun onAndroid13WhatTheKeystoreBlamesOnTheKeyReplacesIt() {
        assertAll(
            { assertIs<FailureVerdict.Replace>(judge(thrown(AospKeystore.loadFailure(AospKeystore.KEY_NOT_FOUND)), 33), "KEY_NOT_FOUND (code 6)") },
            {
                assertIs<FailureVerdict.Replace>(
                    judge(thrown(AospKeystore.loadFailure(AospKeystore.KEY_PERMANENTLY_INVALIDATED)), 33),
                    "KEY_PERMANENTLY_INVALIDATED (code 6)",
                )
            },
            { assertIs<FailureVerdict.Replace>(judge(thrown(AospKeystore.signFailure(AospKeystore.VALUE_CORRUPTED)), 33), "VALUE_CORRUPTED (code 7)") },
            { assertIs<FailureVerdict.Replace>(judge(thrown(UnrecoverableKeyException("no cause")), 33), "UnrecoverableKeyException, no Keystore cause") },
            { assertIs<FailureVerdict.Replace>(judge(thrown(KeyPermanentlyInvalidatedException()), 33), "permanently invalidated") },
        )
    }

    /**
     * On Android 13 and later, what names neither the key nor the Keystore is of unknown cause — code 10
     * with no flag included: AOSP's KeyMint bucket holds `INVALID_KEY_BLOB` and passing TEE faults alike.
     */
    @Test
    fun onAndroid13WhatNothingExplainsIsOfUnknownCause() {
        val badBlob = AospKeystore.keystoreException(AospKeystore.INVALID_KEY_BLOB)
        assertAll(
            { assertEquals(10, badBlob.numericErrorCode, "precondition: INVALID_KEY_BLOB is public code 10") },
            { assertFalse(badBlob.isSystemError || badBlob.isTransientFailure, "precondition: with no flag") },
            { assertIs<FailureVerdict.Unknown>(judge(thrown(AospKeystore.signFailure(AospKeystore.INVALID_KEY_BLOB)), 33), "INVALID_KEY_BLOB") },
            { assertIs<FailureVerdict.Unknown>(judge(thrown(AospKeystore.loadFailure(UNMAPPED_CODE)), 33), "a code AOSP has no entry for") },
            { assertIs<FailureVerdict.Unknown>(judge(thrown(ProviderException("no cause")), 33), "a failure with no Keystore cause") },
            { assertIs<FailureVerdict.Unknown>(judge(KeystoreFailure.NoCertificate, 33), "a certificate that did not come back") },
        )
    }

    /** Below Android 13 nothing says whose failure it is: all are of unknown cause, but permanent invalidation. */
    @Test
    fun belowAndroid13EveryFailureIsOfUnknownCauseButPermanentInvalidation() {
        val failures = listOf(
            thrown(AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR)),
            thrown(AospKeystore.signFailure(AospKeystore.VALUE_CORRUPTED)),
            thrown(UnrecoverableKeyException("no cause")),
            thrown(ProviderException("no cause")),
            KeystoreFailure.NoCertificate,
        )
        val verdicts = listOf(31, 32).flatMap { sdk -> failures.map { judge(it, sdk) } }
        assertAll(
            { assertTrue(verdicts.all { it is FailureVerdict.Unknown }, "every failure is of unknown cause below 33: $verdicts") },
            { assertIs<FailureVerdict.Replace>(judge(thrown(KeyPermanentlyInvalidatedException()), 31), "permanent invalidation replaces at once") },
        )
    }

    // ── A failure of unknown cause: one hour ─────────────────────────────────

    /** A run of failures of unknown cause shorter than an hour throws and keeps the key. */
    @Test
    fun aRunUnderAnHourKeepsTheKey() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        rig.keystore.loadFault = { AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR) }
        val first = failureOf { rig.launch().deviceKey() }
        val since = rig.failingSince()
        rig.clock += MINUTE * 59
        val later = failureOf { rig.launch().deviceKey() }
        rig.keystore.loadFault = null
        val after = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(first is IllegalStateException && later is IllegalStateException, "both throw: $first, $later") },
            { assertEquals(T, since, "the first failure starts the run") },
            { assertEquals(1, rig.keystore.generated, "no key is made in 59 minutes") },
            { assertEquals(held, after, "and the key is the same key") },
        )
    }

    /**
     * A failure of unknown cause once the run is an hour old replaces the key, when a throwaway key shows that
     * the Keystore works and so the key is what is damaged (#4478). Nothing is left of the throwaway key.
     */
    @Test
    fun aRunAnHourOldReplacesAKeyThatIsDamagedInAWorkingKeystore() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        rig.keystore.damage(rig.alias) { AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR) }
        failureOf { rig.launch().deviceKey() }
        val madeWithinTheHour = rig.keystore.generatedAliases.size
        rig.clock += HOUR
        val replaced = rig.launch().deviceKey().id
        val since = rig.failingSince()
        assertAll(
            { assertEquals(1, madeWithinTheHour, "within the hour no key is made, a throwaway one included") },
            { assertNotEquals(held, replaced, "an hour of failures replaces the key") },
            { assertEquals(listOf(rig.alias) + rig.throwaway + rig.alias, rig.keystore.generatedAliases, "a throwaway key first, then one new key") },
            { assertEquals(listOf(rig.alias), rig.keystore.aliases(), "and only the new key is left") },
            { assertNull(since, "and the run is cleared") },
        )
    }

    /**
     * An hour of failures in which the Keystore as a whole is unwell keeps the key, on each side of Android 13:
     * the throwaway key fails too, so nothing says the key is damaged (#4478). The launch throws as it does
     * within the hour, and the key reads back once the Keystore is well.
     */
    @Test
    fun anUnwellKeystoreKeepsTheKeyPastTheHour() = runTest {
        val unwell = mapOf<String, FakeKeystore.() -> Unit>(
            "it loads no key" to { loadFault = { AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR) } },
            "it signs with no key, though it makes and deletes them" to { signFault = { AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR) } },
            "it gives no certificate" to { certificateLost = true },
        )
        val outcomes = listOf(32, 35).flatMap { sdk ->
            unwell.map { (name, fault) ->
                val rig = Rig(sdk)
                val held = rig.launch().deviceKey().id
                rig.keystore.fault()
                failureOf { rig.launch().deviceKey() }
                rig.clock += HOUR * 2
                val late = failureOf { rig.launch().deviceKey() }
                val tried = rig.keystore.generatedAliases.drop(1)
                rig.keystore.recover()
                "$name, API $sdk" to listOf(late is IllegalStateException, tried == rig.throwaway, rig.launch().deviceKey().id == held, rig.failingSince() == null)
            }
        }
        assertAll(
            *outcomes.map { (name, outcome) ->
                { assertEquals(List(4) { true }, outcome, "$name: throws IllegalStateException, tried a throwaway key, kept the key, and the run is cleared") }
            }.toTypedArray(),
        )
    }

    /**
     * Past the hour, an outage that ends with the failed read costs no key (#4478): the throwaway key works, and
     * so does the key itself on a second read, so it is handed out and the run is over. That is what a restarted
     * keystore2 may answer: the first call fails on the connection that died, and the next one reconnects.
     */
    @Test
    fun anOutageThatEndsWithTheFailedReadKeepsTheKey() = runTest {
        val ends = mapOf<String, FakeKeystore.() -> Unit>(
            "loading, a dead connection" to { loadFault = { loadFault = null; NullPointerException("rig") } },
            "signing, a system error" to { signFault = { signFault = null; AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR) } },
        )
        val outcomes = listOf(32, 35).flatMap { sdk ->
            ends.map { (name, faultOnce) ->
                val rig = Rig(sdk)
                val held = rig.launch().deviceKey().id
                rig.keystore.faultOnce()
                val early = failureOf { rig.launch().deviceKey() }
                rig.clock += HOUR
                rig.keystore.faultOnce()
                val late = rig.launch().deviceKey().id
                val made = rig.keystore.generatedAliases.toList()
                "$name, API $sdk" to listOf(
                    early is IllegalStateException,
                    made == listOf(rig.alias) + rig.throwaway,
                    late == held,
                    rig.failingSince() == null,
                )
            }
        }
        assertAll(
            *outcomes.map { (name, outcome) ->
                { assertEquals(List(4) { true }, outcome, "$name: the first failure throws; an hour on only a throwaway key is made, the same key returned, and the run cleared") }
            }.toTypedArray(),
        )
    }

    /**
     * Past the hour, with a throwaway key that works, a second read that fails in a way the platform calls
     * temporary keeps the key: only a failure that says nothing of passing allows replacing it (#4478).
     */
    @Test
    fun aSecondReadThatFailsForNowKeepsTheKey() = runTest {
        val temporary = mapOf<String, Pair<Int, () -> Exception>>(
            "SECURE_HW_BUSY, API 33" to (33 to { AospKeystore.signFailure(AospKeystore.SECURE_HW_BUSY) }),
            "LOCKED, API 33" to (33 to { AospKeystore.signFailure(AospKeystore.LOCKED) }),
            "BackendBusyException, API 31" to (31 to { BackendBusyException(100) }),
        )
        val outcomes = temporary.map { (name, fault) ->
            val rig = Rig(fault.first)
            val held = rig.launch().deviceKey().id
            val well = rig.keystore.snapshot()
            rig.keystore.damage(rig.alias) { ProviderException("rig") }
            failureOf { rig.launch().deviceKey() }
            rig.clock += HOUR
            var reads = 0
            rig.keystore.damage(rig.alias) { if (reads++ == 0) ProviderException("rig") else fault.second() }
            val late = failureOf { rig.launch().deviceKey() }
            val made = rig.keystore.generatedAliases.toList()
            well()
            name to listOf(late is IllegalStateException, reads == 2, made == listOf(rig.alias) + rig.throwaway, rig.launch().deviceKey().id == held)
        }
        assertAll(
            *outcomes.map { (name, outcome) ->
                { assertEquals(List(4) { true }, outcome, "$name: throws, on the second read, making only a throwaway key, and keeps the key") }
            }.toTypedArray(),
        )
    }

    /**
     * A key both damaged and in an unwell Keystore is kept past the hour, whichever step the throwaway key fails
     * at, and replaced at the first launch once the Keystore is well: the run is not started again.
     */
    @Test
    fun aDamagedKeyWaitsForTheKeystoreToWorkAndIsThenReplaced() = runTest {
        val steps = mapOf<String, FakeKeystore.() -> Unit>(
            "makes no key" to { generateFault = { ProviderException("rig") } },
            "deletes no key" to { deleteFault = { ProviderException("rig") } },
        )
        val outcomes = steps.map { (name, fault) ->
            val rig = Rig(sdk = 33)
            val held = rig.launch().deviceKey().id
            rig.keystore.damage(rig.alias) { AospKeystore.signFailure(AospKeystore.INVALID_KEY_BLOB) }
            failureOf { rig.launch().deviceKey() }
            rig.clock += HOUR
            rig.keystore.fault()
            val late = failureOf { rig.launch().deviceKey() }
            val madeLate = rig.keystore.generatedAliases.count { it == rig.alias }
            rig.keystore.recover()
            val next = rig.launch().deviceKey().id
            name to listOf(late is IllegalStateException, madeLate == 1, next != held)
        }
        assertAll(*outcomes.map { (name, outcome) -> { assertEquals(List(3) { true }, outcome, "$name: throws, keeps the key, then replaces it") } }.toTypedArray())
    }

    /** A Keystore that stops between the key and its certificate throws `IllegalStateException`, not its own exception, and keeps the key. */
    @Test
    fun aCertificateReadThatThrowsIsAFailedRead() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        val stopsHalfway = object : KeystoreBackend by rig.keystore {
            override fun getCertificatePublicKey(alias: String): PublicKey? = throw NullPointerException("rig")
        }
        val failure = failureOf { AndroidKeystoreDeviceKeyStore(rig.alias, rig.directory, stopsHalfway, rig.sdk, { rig.clock }) {}.deviceKey() }
        val after = rig.launch().deviceKey().id
        assertAll(
            { assertIs<NullPointerException>(assertIs<IllegalStateException>(failure, "throws: $failure").cause, "its cause") },
            { assertEquals(held, after, "and the key is kept") },
        )
    }

    /** With nowhere to note the throwaway key none is made, so the key is kept, and the call throws as it does within the hour. */
    @Test
    fun aThrowawayKeyThatCannotBeNotedKeepsTheKey() = runTest {
        val rig = Rig(sdk = 31)
        rig.launch().deviceKey()
        rig.keystore.damage(rig.alias) { NullPointerException("rig") }
        failureOf { rig.launch().deviceKey() }
        rig.clock += HOUR
        val late = failureOf { rig.launch(beforeMarker = { throw IOException("rig: the disk is full") }).deviceKey() }
        assertAll(
            { assertIs<NullPointerException>(assertIs<IllegalStateException>(late, "throws: $late").cause, "with the Keystore's failure as its cause") },
            { assertEquals(listOf(rig.alias), rig.keystore.generatedAliases, "and makes no key") },
        )
    }

    /** A cancellation met while the throwaway key is used is thrown on: it says nothing of the key, which is kept. */
    @Test
    fun aCancelledThrowawayKeyKeepsTheKey() = runTest {
        val rig = Rig(sdk = 31)
        rig.launch().deviceKey()
        rig.keystore.damage(rig.alias) { NullPointerException("rig") }
        failureOf { rig.launch().deviceKey() }
        rig.clock += HOUR
        rig.keystore.onChange = { if (rig.keystore.holds(rig.throwaway.last())) rig.keystore.signFault = { CancellationException("rig") } }
        val thrown = try {
            rig.launch().deviceKey()
            null
        } catch (e: CancellationException) {
            e
        }
        assertAll(
            { assertEquals("rig", thrown?.message, "thrown on") },
            { assertEquals(listOf(rig.alias), rig.keystore.aliases(), "with the key kept and the throwaway key gone") },
        )
    }

    /** A Keystore that will not delete a key it calls damaged throws `IllegalStateException` with its own as the cause, and the key stays. */
    @Test
    fun aDamagedKeyThatCannotBeDeletedIsAnIllegalState() = runTest {
        val rig = Rig(sdk = 33)
        rig.launch().deviceKey()
        rig.keystore.damage(rig.alias) { AospKeystore.signFailure(AospKeystore.VALUE_CORRUPTED) }
        rig.keystore.deleteFault = { java.security.KeyStoreException("rig: keystore2 answered SYSTEM_ERROR") }
        val refused = failureOf { rig.launch().deviceKey() }
        assertAll(
            { assertIs<java.security.KeyStoreException>(assertIs<IllegalStateException>(refused, "throws: $refused").cause, "its cause") },
            { assertEquals(listOf(rig.alias), rig.keystore.generatedAliases, "and no key is made") },
        )
    }

    /** A successful read clears the run, so the hour is counted from the first failure after it. */
    @Test
    fun aSuccessfulReadClearsTheRun() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        val fault = { AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR) }
        rig.keystore.loadFault = fault
        failureOf { rig.launch().deviceKey() }
        rig.clock += MINUTE * 30
        rig.keystore.loadFault = null
        rig.launch().deviceKey()
        val clearedBySuccess = rig.failingSince()
        rig.clock += MINUTE * 20
        rig.keystore.loadFault = fault
        failureOf { rig.launch().deviceKey() }
        val restarted = rig.failingSince()
        rig.clock += MINUTE * 40 // 90 minutes since the first failure, 40 since the run restarted
        val late = failureOf { rig.launch().deviceKey() }
        rig.keystore.loadFault = null
        val after = rig.launch().deviceKey().id
        assertAll(
            { assertNull(clearedBySuccess, "a successful read clears the run") },
            { assertEquals(T + MINUTE * 50, restarted, "the next failure starts a new one") },
            { assertTrue(late is IllegalStateException, "40 minutes into it, a failure throws: $late") },
            { assertEquals(held, after, "and the key is kept") },
        )
    }

    /** Failures from different processes — different store instances — are one run: the hour is the Keystore's, not a process's. */
    @Test
    fun failuresFromDifferentProcessesShareOneRun() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        rig.keystore.damage(rig.alias) { AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR) }
        val ui = rig.launch()
        val sync = rig.launch()
        failureOf { ui.deviceKey() }
        rig.clock += MINUTE * 20
        failureOf { sync.deviceKey() }
        rig.clock += MINUTE * 20
        failureOf { ui.deviceKey() }
        val since = rig.failingSince()
        rig.clock += MINUTE * 20
        val replaced = rig.launch().deviceKey().id
        assertAll(
            { assertEquals(T, since, "three failures from two processes, one run, started by the first") },
            { assertNotEquals(held, replaced, "and an hour after it began the key is replaced") },
        )
    }

    /** A run that started in the future — the clock moved back — is read as starting now. */
    @Test
    fun aRunStartedInTheFutureIsReadAsNow() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        rig.plantFailingSince(T + HOUR * 10)
        rig.keystore.loadFault = { AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR) }
        val first = failureOf { rig.launch().deviceKey() }
        val since = rig.failingSince()
        rig.clock += MINUTE * 59
        val later = failureOf { rig.launch().deviceKey() }
        rig.keystore.loadFault = null
        val after = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(first is IllegalStateException && later is IllegalStateException, "both throw: $first, $later") },
            { assertEquals(T, since, "the future start is replaced by now") },
            { assertEquals(held, after, "and the key is kept") },
        )
    }

    /**
     * On Android 13 and later a failure the Keystore calls its own never starts a run, however long it
     * lasts: `SECURE_HW_BUSY`, transient and a system error both.
     */
    @Test
    fun onAndroid13AKeystoreFailureNeverReplacesTheKey() = runTest {
        val rig = Rig(sdk = 33)
        val held = rig.launch().deviceKey().id
        rig.keystore.loadFault = { AospKeystore.loadFailure(AospKeystore.SECURE_HW_BUSY) }
        val failures = List(3) {
            failureOf { rig.launch().deviceKey() }.also { rig.clock += HOUR }
        }
        val since = rig.failingSince()
        rig.keystore.loadFault = null
        val after = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(failures.all { it is IllegalStateException }, "three hours of failures throw: $failures") },
            { assertNull(since, "and start no run") },
            { assertEquals(held, after, "and the key is the same key") },
        )
    }

    /**
     * On Android 13 and later a system error that is neither transient nor a wait for the user — what a
     * corrupted blob-metadata row answers — throws and keeps the key for the hour, then replaces it (#3761).
     */
    @Test
    fun onAndroid13ASystemErrorWaitsTheHourThenReplaces() = runTest {
        val rig = Rig(sdk = 33)
        val held = rig.launch().deviceKey().id
        rig.keystore.damage(rig.alias) { AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR) }
        val early = failureOf { rig.launch().deviceKey() }
        val since = rig.failingSince()
        rig.clock += MINUTE * 59
        val later = failureOf { rig.launch().deviceKey() }
        val madeWithinTheHour = rig.keystore.generated
        rig.clock += MINUTE
        val replaced = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(early is IllegalStateException && later is IllegalStateException, "within the hour both throw: $early, $later") },
            { assertEquals(T, since, "the first failure starts a run") },
            { assertEquals(1, madeWithinTheHour, "no key is made in 59 minutes") },
            { assertNotEquals(held, replaced, "an hour on the key is replaced") },
            { assertEquals(2, rig.keystore.generatedAliases.count { it == rig.alias }, "with one new key") },
        )
    }

    /**
     * A stopped Keystore costs no device key, however long it lasts, and past the hour it throws what it threw
     * before it: `IllegalStateException`, with the bare `NullPointerException` a stopped keystore2 answers as
     * its cause, never that exception itself (#4478).
     */
    @Test
    fun aStoppedKeystoreNeverReplacesTheDeviceKey() = runTest {
        val outcomes = listOf(32, 35).map { sdk ->
            val rig = Rig(sdk)
            val held = rig.launch().deviceKey().id
            rig.keystore.down = { NullPointerException() }
            val first = failureOf { rig.launch().deviceKey() }
            rig.clock += HOUR * 2
            val later = failureOf { rig.launch().deviceKey() }
            rig.keystore.down = null
            val threw = listOf(first, later).map { it is IllegalStateException && it.cause is NullPointerException }
            Triple(threw, rig.launch().deviceKey().id == held, rig.keystore.generated)
        }

        assertEquals(List(2) { Triple(listOf(true, true), true, 1) }, outcomes, "both launches throw, and the same key reads back")
    }

    /** On Android 13 and later code 10 with no flag — a bad blob or a passing TEE fault — waits the hour. */
    @Test
    fun onAndroid13AnUnflaggedKeyMintFailureWaitsTheHour() = runTest {
        val rig = Rig(sdk = 33)
        val held = rig.launch().deviceKey().id
        rig.keystore.damage(rig.alias) { AospKeystore.signFailure(AospKeystore.INVALID_KEY_BLOB) }
        val early = failureOf { rig.launch().deviceKey() }
        rig.clock += HOUR
        val replaced = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(early is IllegalStateException, "the first failure throws: $early") },
            { assertNotEquals(held, replaced, "an hour later the key is replaced") },
        )
    }

    /** A Keystore that is busy while signing the self-test, on Android 13 and later, throws and keeps the key. */
    @Test
    fun onAndroid13ATransientSigningFailureThrowsAndKeepsTheKey() = runTest {
        val rig = Rig(sdk = 33)
        val held = rig.launch().deviceKey().id
        rig.keystore.signFault = { AospKeystore.signFailure(AospKeystore.SECURE_HW_BUSY) }
        val failure = failureOf { rig.launch().deviceKey() }
        rig.keystore.signFault = null
        val after = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(failure is IllegalStateException, "throws: $failure") },
            { assertEquals(1, rig.keystore.generated, "makes no key") },
            { assertEquals(held, after, "and the key is the same key") },
        )
    }

    /**
     * A key whose certificate does not come back is a failure of unknown cause on every version: it waits
     * the hour, and a certificate that is still missing then is replaced with the key.
     */
    @Test
    fun aKeyWithoutItsCertificateIsReplacedAfterAnHour() = runTest {
        val rig = Rig(sdk = 31)
        rig.keystore.plant(rig.alias, null, FakeKeystore.newPair().private)
        val early = failureOf { rig.launch().deviceKey() }
        val madeEarly = rig.keystore.generated
        rig.clock += HOUR
        val made = rig.launch().deviceKey().id
        val again = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(early is IllegalStateException, "the first launch throws: $early") },
            { assertEquals(0, madeEarly, "and makes no key") },
            { assertEquals(1, rig.keystore.generatedAliases.count { it == rig.alias }, "an hour later one is made") },
            { assertEquals(made, again, "and kept") },
        )
    }

    /**
     * On Android 12 and later the Keystore cannot hold an EC key without its certificate, so a key that
     * comes back without one is a certificate read that failed: it throws and keeps the key, never
     * "half-made".
     */
    @Test
    fun onAndroid13AMissingCertificateIsAFailedReadNotAHalfMadeKey() = runTest {
        val rig = Rig(sdk = 33)
        val held = rig.launch().deviceKey().id
        rig.keystore.certificateLost = true
        val failure = failureOf { rig.launch().deviceKey() }
        val since = rig.failingSince()
        rig.keystore.certificateLost = false
        val after = rig.launch().deviceKey().id
        assertAll(
            { assertTrue(failure is IllegalStateException, "throws: $failure") },
            { assertEquals(1, rig.keystore.generated, "makes no key") },
            { assertEquals(T, since, "and starts a run") },
            { assertEquals(held, after, "and the key is the same key") },
        )
    }

    // ── No key ───────────────────────────────────────────────────────────────

    /** No key is a first launch, on every version: the key is made at once. */
    @Test
    fun noKeyIsAFirstLaunch() = runTest {
        val made = listOf(31, 33).map { sdk ->
            val rig = Rig(sdk)
            val before = rig.keystore.holds(rig.alias)
            rig.launch().deviceKey()
            !before && rig.keystore.generated == 1 && rig.failingSince() == null
        }
        assertEquals(listOf(true, true), made, "made at once, with no run started, at API 31 and 33")
    }

    /**
     * From Android 12 `getKey` answers "no key" for `KEY_NOT_FOUND` and nothing else, so a key deleted from
     * under the store is made again at once. The marker an earlier kuilt wrote, when "no key" could be a
     * Keystore that did not answer, changes nothing.
     */
    @Test
    fun aKeyDeletedFromUnderTheStoreIsMadeAgainAtOnce() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        rig.keystore.delete(rig.alias)
        rig.plantLegacyMarker()
        val gone = !rig.keystore.holds(rig.alias)
        val marked = rig.legacyMarked()
        val again = rig.launch().deviceKey().id
        val since = rig.failingSince()
        assertAll(
            { assertTrue(gone, "precondition: the key is gone from the Keystore") },
            { assertTrue(marked, "precondition: the old marker is there") },
            { assertNotEquals(held, again, "a new key is made at once") },
            { assertEquals(2, rig.keystore.generated, "one new key") },
            { assertNull(since, "and no run is started") },
        )
    }

    /** A key that fails to be made is made at the next launch, at once. */
    @Test
    fun aKeyThatFailedToBeMadeIsMadeAtTheNextLaunch() = runTest {
        val rig = Rig(sdk = 31)
        rig.keystore.generateFault = { ProviderException("test: generation failed") }
        val failure = failureOf { rig.launch().deviceKey() }
        val made = failureOf { rig.launch().deviceKey() }
        assertAll(
            { assertNotNull(failure, "precondition: the first launch failed to make a key") },
            { assertNull(made, "so the next launch makes one at once: $made") },
            { assertEquals(1, rig.keystore.generated, "one key") },
        )
    }

    /**
     * A Keystore that refuses to delete the device key fails the forget with [IllegalStateException] and the
     * Keystore's own exception as its cause, not that exception itself (#4495). Forgetting again finishes.
     */
    @Test
    fun aForgetTheKeystoreRefusesIsAnIllegalState() = runTest {
        val rig = Rig(sdk = 31)
        val made = rig.launch().deviceKey().id
        rig.keystore.deleteFault = { java.security.KeyStoreException("rig: keystore2 answered SYSTEM_ERROR") }
        val refused = failureOf { rig.launch().forget() }
        rig.keystore.deleteFault = null
        val again = failureOf { rig.launch().forget() }
        val next = rig.launch().deviceKey().id
        assertAll(
            { assertIs<java.security.KeyStoreException>(assertIs<IllegalStateException>(refused, "forget: $refused").cause, "its cause") },
            { assertNull(again, "the next forget does not throw: $again") },
            { assertNotEquals(made, next, "and erases the key") },
        )
    }

    /** `forget` deletes the marker an earlier kuilt wrote, so a forgotten store leaves none of it behind. */
    @Test
    fun forgetDeletesTheLegacyMarker() = runTest {
        val rig = Rig(sdk = 31)
        rig.launch().deviceKey()
        rig.plantLegacyMarker()
        val before = rig.legacyMarked()
        rig.launch().forget()
        val after = rig.legacyMarked()
        assertAll(
            { assertTrue(before, "precondition: the old marker is there") },
            { assertFalse(after, "forget deletes it") },
        )
    }

    /**
     * `forget` deletes the grants a crash left half-committed, which name the device it is erasing. The
     * leftover is planted by hand, under the name the grants store gives its own temporary file, written
     * out here so a store that renames it reds this test.
     */
    @Test
    fun forgetLeavesOnlyTheLockFiles() = runTest {
        val rig = Rig(sdk = 31)
        val store = rig.launch()
        val me = store.deviceKey().id
        store.keepGrant(Grant.issue(DeviceKey.generate(), me, GrantScope.AnyRoomOfIssuer, issuedAt = 1_000, notAfter = Grant.NO_EXPIRY))
        File(rig.directory, "grants.tmp").writeBytes(byteArrayOf(1, 2, 3))
        val before = rig.directory.list().orEmpty().toSet()
        store.forget()
        val after = rig.directory.list().orEmpty().toSet()
        assertAll(
            { assertTrue(before.containsAll(setOf("grants", "grants.tmp")), "precondition: the grants and the leftover were there: $before") },
            { assertEquals(setOf(AndroidKeystoreDeviceKeyStore.LOCK_FILE, AndroidKeystorePersonaKeys.PROBE_LOCK), after, "only the two lock files, which stay empty, are left") },
            { assertEquals(emptyList(), after.filter { File(rig.directory, it).length() > 0 }, "and both are empty") },
        )
    }

    // ── The self-test's verify ──────────────────────────────────────────────

    /**
     * The self-test verifies in the software provider, not the Keystore, and a provider that fails there
     * says nothing about the key (#3596). The call throws, the key is not deleted, no key is made, and
     * the next launch reads the same key. Before the fix the fault read as a signature that does not
     * verify, which deletes the key at once on every version.
     */
    @Test
    fun aVerifyFaultKeepsTheKey() = runTest {
        val rig = Rig(sdk = 33)
        val held = rig.launch().deviceKey().id
        val verifier = FaultingVerifier(faults = 1)

        val failure = failureOf { rig.launch(verifier = verifier).deviceKey() }
        // Read before the next launch: a good read clears it.
        val failingSince = rig.failingSince()
        val afterwards = rig.launch().deviceKey().id

        // Not `keystore.holds(alias)`: a replacement deletes and remakes under the same alias, so the
        // alias is held either way. The count and the name are what tell the two apart.
        assertAll(
            { assertEquals(1, verifier.faulted, "the rig fired: the self-test's verify failed once") },
            { assertTrue(failure is IllegalStateException, "the fault throws IllegalStateException: $failure") },
            { assertNull(failingSince, "no run of Keystore failures is started: the fault never reaches judge") },
            { assertEquals(1, rig.keystore.generated, "no key is made") },
            { assertEquals(held, afterwards, "and the same key reads back") },
        )
    }

    /**
     * The slow path of the same mistake. Below Android 13 every Keystore failure is of unknown cause,
     * and an hour of them replaces the key. A verify fault weighed as one would do just that, so two
     * an hour apart must still keep the key: it is the provider failing, not the Keystore.
     */
    @Test
    fun verifyFaultsAnHourApartKeepTheKeyBelowAndroid13() = runTest {
        val rig = Rig(sdk = 31)
        val held = rig.launch().deviceKey().id
        val verifier = FaultingVerifier(faults = 2)

        val first = failureOf { rig.launch(verifier = verifier).deviceKey() }
        rig.clock += HOUR
        val second = failureOf { rig.launch(verifier = verifier).deviceKey() }
        val afterwards = rig.launch().deviceKey().id

        assertAll(
            { assertEquals(2, verifier.faulted, "the rig fired: the self-test's verify failed twice") },
            { assertTrue(first is IllegalStateException, "the first fault throws: $first") },
            { assertTrue(second is IllegalStateException, "and so does the second, an hour on: $second") },
            { assertEquals(1, rig.keystore.generated, "no key is made") },
            { assertEquals(held, afterwards, "and the same key reads back") },
        )
    }

    /** And a key that does not sign for its certificate's name, verified through the same seam, is still replaced. */
    @Test
    fun aVerifyThatRunsAndRefusesStillReplacesTheKey() = runTest {
        val rig = Rig(sdk = 33)
        val named = FakeKeystore.newPair()
        rig.keystore.plant(rig.alias, named.public, FakeKeystore.newPair().private)
        val verifier = FaultingVerifier(faults = 0)

        val replacement = rig.launch(verifier = verifier).deviceKey().id
        val planted = independentNameOf(named.public)

        assertAll(
            { assertEquals(2, verifier.calls, "the provider's verify ran: on the planted key, then on its replacement") },
            { assertNotEquals(planted, replacement, "and the key was replaced") },
            { assertEquals(1, rig.keystore.generated, "with one new key") },
        )
    }

    // ── Other entries ────────────────────────────────────────────────────────

    /** A certificate with no key is what `getKey` answers `null` for: no key, so one is made at once. */
    @Test
    fun aCertificateWithoutAKeyIsNoKey() = runTest {
        val rig = Rig(sdk = 33)
        rig.keystore.plant(rig.alias, FakeKeystore.newPair().public, null)
        val made = rig.launch().deviceKey().id
        val again = rig.launch().deviceKey().id
        assertAll(
            { assertEquals(1, rig.keystore.generated, "one key made") },
            { assertEquals(made, again, "and kept") },
        )
    }

    /** `KeyPermanentlyInvalidatedException` replaces the key at once, on every version. */
    @Test
    fun aPermanentlyInvalidatedKeyIsReplacedAtOnceOnEveryVersion() = runTest {
        val replaced = listOf(31, 33).map { sdk ->
            val rig = Rig(sdk)
            val held = rig.launch().deviceKey().id
            rig.keystore.damage(rig.alias) { KeyPermanentlyInvalidatedException() }
            val replacement = rig.launch().deviceKey().id
            replacement != held && rig.keystore.generated == 2
        }
        assertEquals(listOf(true, true), replaced, "replaced on the first launch after, at API 31 and 33")
    }

    /** A certificate on another curve is not this device's key: it is replaced, with one warning naming the alias. */
    @Test
    fun aKeyOffP256IsReplacedWithOneWarning() = runTest {
        val rig = Rig(sdk = 33)
        val foreign = FakeKeystore.newPair("secp384r1")
        rig.keystore.plant(rig.alias, foreign.public, foreign.private)

        val (warnings, replacement) = capturing { rig.launch().deviceKey() }
        val text = warnings.joinToString("\n") { it.formattedMessage }
        val signs = replacement.id.verify(MESSAGE, replacement.sign(MESSAGE))

        assertAll(
            { assertEquals(1, rig.keystore.generated, "one new key") },
            { assertTrue(signs, "which signs under its name") },
            { assertEquals(1, warnings.size, "one warning for one replacement: $text") },
            { assertTrue("\"${rig.alias}\"" in text, "the warning names the alias: $text") },
            { assertTrue("P-256" in text, "and the reason: $text") },
        )
    }

    /**
     * Every Keystore failure is logged with its cause, Keystore code and all — a kept key's warning, a
     * replaced key's, and a failed signature's — and the exception the caller sees carries it too.
     */
    @Test
    fun aFailureIsLoggedAndThrownWithItsCause() = runTest {
        val rig = Rig(sdk = 33)
        val key = rig.launch().deviceKey()
        rig.keystore.loadFault = { AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR) }
        val (loadWarnings, loadFailure) = capturing { failureOf { rig.launch().deviceKey() } }
        rig.keystore.loadFault = null
        rig.keystore.signFault = { AospKeystore.signFailure(AospKeystore.SECURE_HW_BUSY) }
        val (signWarnings, signFailure) = capturing { failureOf { key.sign(MESSAGE) } }
        rig.keystore.signFault = null
        rig.keystore.damage(rig.alias) { AospKeystore.signFailure(AospKeystore.VALUE_CORRUPTED) }
        val (replaceWarnings, _) = capturing { rig.launch().deviceKey() }

        fun logged(event: ILoggingEvent): String = generateSequence(event.throwableProxy) { it.cause }.joinToString(" <- ") { it.className }
        fun thrown(failure: Throwable?): String = generateSequence(failure) { it.cause }.joinToString(" <- ") { it::class.java.name }
        val keystoreCause = "android.security.KeyStoreException"

        assertAll(
            { assertTrue(loadFailure is IllegalStateException, "a failed load throws IllegalStateException: $loadFailure") },
            { assertTrue(keystoreCause in thrown(loadFailure), "carrying the Keystore cause: ${thrown(loadFailure)}") },
            { assertTrue(signFailure is IllegalStateException, "a failed signature too: $signFailure") },
            { assertTrue(keystoreCause in thrown(signFailure), "carrying the Keystore cause: ${thrown(signFailure)}") },
            { assertEquals(1, loadWarnings.size, "one warning for the failed load") },
            { assertTrue(keystoreCause in logged(loadWarnings[0]), "logged with its cause: ${logged(loadWarnings[0])}") },
            { assertEquals(1, signWarnings.size, "one warning for the failed signature") },
            { assertTrue(keystoreCause in logged(signWarnings[0]), "logged with its cause: ${logged(signWarnings[0])}") },
            { assertEquals(1, replaceWarnings.size, "one warning for the replacement") },
            { assertTrue(keystoreCause in logged(replaceWarnings[0]), "logged with its cause: ${logged(replaceWarnings[0])}") },
        )
    }

    // ── The one-line default ─────────────────────────────────────────────────

    /** The grants live in `<noBackupDir>/kuilt-identity-<appId>`, and the key under the alias of that name. */
    @Test
    fun platformKeepsGrantsUnderTheNoBackupDirectory() = runTest {
        val noBackup = tempDirectory()
        val keystore = FakeKeystore()
        val store = platformStore("my-app", noBackup, keystore, 33, ::fixedClock)
        val me = store.deviceKey().id
        store.keepGrant(Grant.issue(DeviceKey.generate(), me, GrantScope.AnyRoomOfIssuer, T, T + HOUR))

        // wire vectors: the directory of the passes on Android
        val grantsDirectory = File(noBackup, "kuilt-identity-my-app")
        // end of wire vectors
        val keptAfterReopen = platformStore("my-app", noBackup, keystore, 33, ::fixedClock).grants().size
        val otherApp = platformStore("other-app", noBackup, keystore, 33, ::fixedClock).deviceKey().id
        assertAll(
            // wire vectors: the name of the device key on Android
            { assertTrue(keystore.holds("kuilt-identity-my-app"), "the key is under alias kuilt-identity-my-app") },
            // end of wire vectors
            { assertTrue(grantsDirectory.isDirectory, "the grants directory is under the no-backup directory") },
            { assertEquals(1, keptAfterReopen, "and the grant is kept there") },
            { assertNotEquals(me, otherApp, "another appId is another device") },
        )
    }

    @Test
    fun platformRefusesAnAppIdThatIsNotOneSegment() {
        val noBackup = tempDirectory()
        val refused = listOf("", ".", "..", "a/b", "a b", "../x").filter { appId ->
            try {
                platformStore(appId, noBackup, FakeKeystore(), 33, ::fixedClock)
                false
            } catch (_: IllegalArgumentException) {
                true
            }
        }
        assertEquals(listOf("", ".", "..", "a/b", "a b", "../x"), refused)
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * One fake Keystore, alias, directory and clock at [sdk]; each [launch] is a new store over them, as a
     * new process would open. The clock starts at [T] and moves only when a test moves it.
     */
    private class Rig(val sdk: Int) {
        val keystore = FakeKeystore()
        val alias = "kuilt-identity-test-${UUID.randomUUID()}"
        val directory: File = Files.createTempDirectory("kuilt-keystore-test").toFile()
        var clock: Long = T

        /** The aliases of the throwaway key's two halves, in the order they are made. */
        val throwaway = listOf("$alias:probe-signing", "$alias:probe-sealing")

        /** A new store. */
        fun launch(verifier: SelfTestVerifier = SelfTestVerifier.Provider, beforeMarker: () -> Unit = {}): DeviceKeyStore =
            AndroidKeystoreDeviceKeyStore(alias, directory, keystore, sdk, { clock }, verifier, beforePersonaMarker = beforeMarker) {}

        /** Whether the marker an earlier kuilt wrote is beside the grants. */
        suspend fun legacyMarked(): Boolean =
            FileChannelDurableStore(directory).read(AndroidKeystoreDeviceKeyStore.LEGACY_KEY_MADE) != null

        /** Writes the marker as an earlier kuilt did, once it had made a key. */
        suspend fun plantLegacyMarker() {
            FileChannelDurableStore(directory).write(AndroidKeystoreDeviceKeyStore.LEGACY_KEY_MADE, byteArrayOf(1))
        }

        /** The start of the current run of failures on disk, or `null` when none is running. */
        suspend fun failingSince(): Long? =
            FileChannelDurableStore(directory).read(AndroidKeystoreDeviceKeyStore.FAILING_SINCE)?.let { ByteBuffer.wrap(it).long }

        suspend fun plantFailingSince(at: Long) {
            FileChannelDurableStore(directory).write(
                AndroidKeystoreDeviceKeyStore.FAILING_SINCE,
                ByteBuffer.allocate(Long.SIZE_BYTES).putLong(at).array(),
            )
        }
    }

    /** Takes every fault off the Keystore but a [FakeKeystore.damage]. */
    private fun FakeKeystore.recover() {
        loadFault = null
        signFault = null
        generateFault = null
        deleteFault = null
        certificateLost = false
    }

    private fun thrown(error: Throwable) = KeystoreFailure.Thrown("testing", error)

    /** What [block] threw, or `null` if it returned. This test's own cancellation is never a verdict. */
    private suspend fun failureOf(block: suspend () -> Unit): Exception? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e
    }

    private fun tempDirectory(): File = Files.createTempDirectory("kuilt-keystore-test").toFile()

    private suspend fun <T> capturing(block: suspend () -> T): Pair<List<ILoggingEvent>, T> {
        val logger = LoggerFactory.getLogger("us.tractat.kuilt.identity.AndroidKeystoreDeviceKeyStore") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val result = block()
            return appender.list.filter { it.level == Level.WARN } to result
        } finally {
            logger.detachAppender(appender)
        }
    }

    private companion object {
        /** A positive code in no AOSP mapping, which falls back to ERROR_KEYSTORE_FAILURE with no flags. */
        const val UNMAPPED_CODE = 9_999
        const val T = 1_700_000_000_000L
        const val HOUR = 3_600_000L
        const val MINUTE = 60_000L

        fun fixedClock(): Long = T
        val MESSAGE = "signed by the Keystore key".encodeToByteArray()

        /** A DER INTEGER with [content] as its contents octets, exactly as given. */
        fun integer(content: ByteArray): ByteArray = byteArrayOf(0x02, content.size.toByte()) + content

        fun derSequence(vararg parts: ByteArray): ByteArray {
            val body = parts.fold(ByteArray(0)) { acc, part -> acc + part }
            return byteArrayOf(0x30, body.size.toByte()) + body
        }
    }
}
