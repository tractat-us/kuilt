package us.tractat.kuilt.identity

import android.os.Build
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import us.tractat.kuilt.identity.KeystoreFaults.Outcome
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * What the device's real Keystore throws for each fault the store has to tell apart (#3226), and what
 * the store then does. `FakeKeystore` is built from AOSP's source; these rows are the measurement it
 * was built without. Each row logs the full cause chain under [TAG], so a run on new hardware says what
 * that hardware answered: `adb logcat -s kuilt-identity-device`.
 */
class KeystoreFaultDeviceTest {
    private val alias = "kuilt-identity-device-test-${UUID.randomUUID()}"
    private val directory: File = deviceFixtureDirectory("kuilt-keystore-device")
    private var clock = START

    private fun store(made: () -> Unit = {}): DeviceKeyStore =
        AndroidKeystoreDeviceKeyStore(alias, directory, AndroidKeystoreBackend, Build.VERSION.SDK_INT, { clock }) { made() }

    @AfterTest
    fun cleanUp() {
        if (DeviceShell.hasRoot) KeystoreFaults.startKeystore()
        KeystoreFaults.deleteTolerantly(alias)
        directory.deleteRecursively()
    }

    /**
     * A stored key blob overwritten with random bytes, as flash corruption or a botched restore leaves it.
     * Whatever the Keystore answers, the store must not judge it [FailureVerdict.Keep] — that would throw
     * on every launch and never replace the key — and within the hour of failures Decided 29 allows, the
     * device carries on under a new key. Where the answer is of unknown cause, the store keeps the key and
     * throws until that hour is up, rather than replacing at once.
     *
     * Measured on emulators (software Keystores): Android 14 signs into `InvalidKeyException` caused by
     * `KeyStoreException` code 10 (`INVALID_KEY_BLOB`), and Android 11 throws `UnrecoverableKeyException`
     * from `getKey` caused by "Invalid key blob". Both are of unknown cause.
     */
    @Test
    fun aCorruptKeyBlobIsReplacedWithinTheHour() = runTest {
        val original = store().deviceKey().id
        val rig = KeystoreFaults.corruptKeyBlob(alias)
        val failure = assertNotNull(backendFailure(), "rig: the corrupted key still answers as present")
        val verdict = judge(failure, Build.VERSION.SDK_INT)
        val atOnce = outcomeOf { store().deviceKey().id }
        clock += 61.minutes.inWholeMilliseconds
        val anHourOn = outcomeOf { store().deviceKey().id }
        record("corrupt key blob", "rig=${rig.trim()} failure=${failure.description} cause=${failure.cause.describeChain()} verdict=${verdict.name} atOnce=$atOnce anHourOn=$anHourOn")
        val replacement = (anHourOn as? Outcome.Returned)?.value ?: (atOnce as? Outcome.Returned)?.value
        assertAll(
            { assertTrue(verdict !is FailureVerdict.Keep, "a corrupt blob is never the Keystore's own trouble: ${failure.cause.describeChain()}") },
            { if (verdict is FailureVerdict.Unknown) assertIs<Outcome.Threw>(atOnce, "of unknown cause, the key is kept until the hour is up") },
            { assertNotNull(replacement, "within the hour the device has a key again: at once $atOnce, an hour on $anHourOn") },
            { assertNotEquals(original, replacement, "and it is a new key") },
        )
    }

    /**
     * A key whose blob metadata row in keystore2's database does not decode. Measured on Android 14,
     * keystore2 answers the signature with `SYSTEM_ERROR`, which [judge] reads as a failure of unknown
     * cause ([FailureVerdict.Unknown], #3761): the store throws and keeps the key until the Keystore has
     * been failing for the hour, then replaces it, since damaged metadata should be replaced, not kept.
     */
    @Test
    fun aCorruptBlobMetadataRowIsKeptForTheHourThenReplaced() = runTest {
        assumeTrue("needs KeyStoreException's flags, Android 13 and later", Build.VERSION.SDK_INT >= KEYSTORE_EXCEPTION_API)
        val original = store().deviceKey().id
        KeystoreFaults.corruptBlobMetadata(alias)
        val failure = assertNotNull(backendFailure(), "rig: the key still answers as present")
        val verdict = judge(failure, Build.VERSION.SDK_INT)
        var madeAtOnce = 0
        val atOnce = outcomeOf { store { madeAtOnce++ }.deviceKey().id }
        clock += 59.minutes.inWholeMilliseconds
        val withinTheHour = outcomeOf { store { madeAtOnce++ }.deviceKey().id }
        clock += 2.minutes.inWholeMilliseconds
        var madeAnHourOn = 0
        val anHourOn = outcomeOf { store { madeAnHourOn++ }.deviceKey().id }
        record(
            "corrupt blob metadata",
            "failure=${failure.description} cause=${failure.cause.describeChain()} verdict=${verdict.name} " +
                "atOnce=${atOnce.describe()} withinTheHour=${withinTheHour.describe()} anHourOn=${anHourOn.describe()}",
        )
        val replacement = (anHourOn as? Outcome.Returned)?.value
        assertAll(
            { assertIs<FailureVerdict.Unknown>(verdict, "SYSTEM_ERROR is of unknown cause: ${failure.cause.describeChain()}") },
            { assertIs<Outcome.Threw>(atOnce, "the store throws at once") },
            { assertIs<Outcome.Threw>(withinTheHour, "and 59 minutes on") },
            { assertEquals(0, madeAtOnce, "making no key within the hour") },
            { assertNotNull(replacement, "an hour on the device has a key again: ${anHourOn.describe()}") },
            { assertEquals(1, madeAnHourOn, "one new key") },
            { assertNotEquals(original, replacement, "and it is a new key") },
        )
    }

    /**
     * The Keystore daemon stopped. `getKey` throws rather than answering "no key" ([KeystoreBackend]'s
     * claim, read from AOSP), so the store throws, makes no key, and the key is still held. An hour on it is
     * the same, because the throwaway key fails too (#4478). Once the daemon is back the process reconnects and
     * the same key reads again.
     */
    @Test
    fun aStoppedKeystoreIsRefusedNotReplaced() = runTest {
        val original = store().deviceKey().id
        KeystoreFaults.stopKeystore()
        val getKey = KeystoreFaults.bounded { AndroidKeystoreBackend.getKey(alias) }
        val getCertificate = KeystoreFaults.bounded { AndroidKeystoreBackend.getCertificatePublicKey(alias) }
        var made = 0
        val during = outcomeOf { store { made++ }.deviceKey().id }
        clock += 61.minutes.inWholeMilliseconds
        val anHourOn = outcomeOf { store { made++ }.deviceKey().id }
        KeystoreFaults.startKeystore()
        val after = outcomeOf { store().deviceKey().id }
        val onDisk = KeystoreFaults.keyBlobExists(alias)
        record(
            "stopped keystore",
            "getKey=${getKey.describe()} getCertificate=${getCertificate.describe()} store=${during.describe()} " +
                "anHourOn=${anHourOn.describe()} after=${after.describe()} blobOnDisk=$onDisk",
        )
        assertAll(
            { assertIs<Outcome.Threw>(getKey, "getKey throws rather than answering no key") },
            { assertIs<Outcome.Threw>(during, "the store throws while the Keystore is down") },
            { assertIs<IllegalStateException>((anHourOn as? Outcome.Threw)?.error, "an hour on it throws the same: ${anHourOn.describe()}") },
            { assertEquals(0, made, "and makes no key") },
            { assertTrue(onDisk, "the key is still held") },
            { assertEquals(Outcome.Returned(original), after, "and reads again once the Keystore is back") },
        )
    }

    /**
     * The Keystore daemon stopped, and a persona key read while it is: the store's failure, not the key's,
     * and the key reads again once the daemon is back (#4462).
     */
    @Test
    fun aStoppedKeystoreBlamesNoPersonaKey() = runTest {
        val made = store().newPersonaKey()
        try {
            KeystoreFaults.stopKeystore()
            val during = outcomeOf { store().personaKey(made.handle)?.id }
            KeystoreFaults.startKeystore()
            val after = outcomeOf { store().personaKey(made.handle)?.id }
            record("stopped keystore, persona key", "during=${during.describe()} after=${after.describe()}")
            assertAll(
                { assertIs<PersonaKeyStoreUnavailableException>((during as? Outcome.Threw)?.error, "the store's failure: ${during.describe()}") },
                { assertEquals(Outcome.Returned(made.id), after, "and the key reads again") },
            )
        } finally {
            KeystoreFaults.startKeystore()
            store().forgetPersonaKey(made.handle)
        }
    }

    /**
     * keystore2 answers an error to a listing of the aliases, for that one call, and is well before and after.
     * JCA hides it: the list comes back empty, with nothing thrown, measured on Android 12. A forget of the
     * whole device throws rather than leave a persona key no file names, and the next one erases it (#4479).
     *
     * A stopped keystore2 is the other case, and throws from the listing itself.
     */
    @Test
    fun aKeystoreThatFailsToListFailsAForgetOfTheDevice() = runTest {
        val orphan = store().newPersonaKey().handle
        val names = listOf(AndroidKeystorePersonaKeys.signingAlias(alias, orphan), AndroidKeystorePersonaKeys.sealingAlias(alias, orphan))
        fun held() = AndroidKeystoreBackend.aliases().count(names::contains)
        try {
            check(AndroidKeystorePersonaKeys.headFile(directory, orphan).delete()) { "rig: no head file to lose" }
            KeystoreFaults.stopKeystore()
            val stopped = KeystoreFaults.bounded { AndroidKeystoreBackend.aliases() }
            KeystoreFaults.startKeystore()
            val before = held()
            var answered: List<String>? = null
            val failsToList = object : KeystoreBackend by AndroidKeystoreBackend {
                override fun aliases(): List<String> = KeystoreFaults.whileListingFails { AndroidKeystoreBackend.aliases() }.also { answered = it }
            }
            val during = outcomeOf { AndroidKeystoreDeviceKeyStore(alias, directory, failsToList, Build.VERSION.SDK_INT, { clock }) {}.forget() }
            val left = held()
            val after = outcomeOf { store().forget() }
            val leftAfter = held()
            record("alias list", "stopped=${stopped.describe()} failing=$answered forget=${during.describe()} left=$left again=${after.describe()} left=$leftAfter")
            assertAll(
                { assertIs<Outcome.Threw>(stopped, "a stopped keystore2 throws") },
                { assertEquals(2, before, "precondition: both keys are listed") },
                { assertEquals(emptyList(), answered, "one that fails to list answers no aliases") },
                { assertIs<IllegalStateException>((during as? Outcome.Threw)?.error, "the forget throws: ${during.describe()}") },
                { assertEquals(2, left, "the keys are still there") },
                { assertIs<Outcome.Returned<Unit>>(after, "the next forget ends: ${after.describe()}") },
                { assertEquals(0, leftAfter, "and erases them") },
            )
        } finally {
            KeystoreFaults.startKeystore()
            names.forEach(KeystoreFaults::deleteTolerantly)
        }
    }

    /**
     * A key that needs the screen lock, after the screen lock is removed. The Keystore is done with it
     * for good — measured on Android 16, keystore2 deletes it, so `getKey` answers no key; older Keystores
     * invalidate it — and the store carries on under one new key at once, on every version. The rig
     * needs no root.
     */
    @Test
    fun aKeyTheScreenLockTookWithItIsReplacedAtOnce() = runTest {
        KeystoreFaults.plantKeyInvalidatedByRemovingTheScreenLock(alias)
        val failure = backendFailure()
        val verdict = failure?.let { judge(it, Build.VERSION.SDK_INT) }
        var made = 0
        val atOnce = outcomeOf { store { made++ }.deviceKey().id }
        record(
            "screen lock removed",
            "backend=${failure?.let { "${it.description}: ${it.cause.describeChain()}" } ?: "no key"} " +
                "verdict=${verdict?.name} store=$atOnce",
        )
        assertAll(
            { assertTrue(verdict == null || verdict is FailureVerdict.Replace, "the Keystore says the key is gone for good, or holds none: $verdict") },
            { assertIs<Outcome.Returned<DidKey>>(atOnce, "the store carries on at once") },
            { assertEquals(1, made, "under one new key") },
        )
    }

    /** The first thing the store would see fail, reading the key under [alias] as it does; `null` for no key. */
    private suspend fun backendFailure(): KeystoreFailure? {
        val signer = try {
            AndroidKeystoreBackend.getKey(alias)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return KeystoreFailure.Thrown("loading the key", e)
        } ?: return null
        val publicKey = AndroidKeystoreBackend.getCertificatePublicKey(alias) ?: return KeystoreFailure.NoCertificate
        return when (val read = readBack(publicKey, signer, SelfTestVerifier.Provider)) {
            is KeystoreRead.Failed -> read.failure
            else -> error("rig: the key read back as $read, so nothing failed")
        }
    }

    private suspend fun <T> outcomeOf(block: suspend () -> T): Outcome<T> = try {
        Outcome.Returned(block())
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Outcome.Threw(e)
    }

    private fun Outcome<*>.describe(): String = when (this) {
        is Outcome.Threw -> "threw ${error.describeChain()}"
        else -> toString()
    }

    private val FailureVerdict.name: String get() = when (this) {
        is FailureVerdict.Replace -> "Replace($why)"
        FailureVerdict.Keep -> "Keep"
        FailureVerdict.Unknown -> "Unknown"
    }

    private fun record(what: String, measured: String) {
        Log.i(TAG, "API ${Build.VERSION.SDK_INT} ${Build.FINGERPRINT}: $what: $measured")
    }

    private companion object {
        const val TAG = "kuilt-identity-device"
        const val START = 1_700_000_000_000L
    }
}
