package us.tractat.kuilt.identity

import android.security.keystore.BackendBusyException
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.tractat.kuilt.identity.AndroidKeystorePersonaKeyStoreTest.Rig
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Whose fault it is when a persona's Keystore keys cannot be read (#4462). A fault that is the key's hides
 * its persona and opens the rest; one that is the Keystore's fails the open and hides nothing, because an
 * app may make a new persona for one that stays hidden. Where the Keystore does not say, the store makes,
 * uses and deletes a throwaway key, and whether that works is the answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidKeystoreRefusedPersonaKeyTest {
    /** Every way the Keystore as a whole can be unwell, on each side of Android 13: no persona is hidden. */
    @Test
    fun aKeystoreThatRefusesEveryKeyFailsTheOpenAndHidesNoPersona(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val faults = mapOf<String, FakeKeystore.() -> Unit>(
            "stopped, a bare NullPointerException from every call" to { down = { NullPointerException() } },
            "SYSTEM_ERROR loading" to { loadFault = { AospKeystore.loadFailure(AospKeystore.SYSTEM_ERROR) } },
            "SYSTEM_ERROR signing, though keys are made and load" to { signFault = { AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR) } },
            "a ProviderException signing" to { signFault = { ProviderException("rig") } },
            "no certificate comes back" to { certificateLost = true },
        )
        val outcomes = listOf(32, 35).flatMap { sdk -> faults.map { (name, fault) -> "$name, API $sdk" to launches(sdk, 2) { _, _ -> fault() } } }

        assertAll(*outcomes.map { (name, outcome) -> { assertEquals(REFUSED_AND_BACK, outcome, name) } }.toTypedArray())
    }

    /** One key is damaged and the Keystore is well: its persona alone is hidden, whatever the key answers. */
    @Test
    fun oneDamagedKeyHidesOnlyItsOwnPersona(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = damages.map { (name, damage) -> name to launches(35, 2, damage) } +
            ("a bad blob, API 32" to launches(32, 2, damages.getValue("a key blob the Keystore cannot use")))

        assertAll(*outcomes.map { (name, outcome) -> { assertEquals("opens with 1 of 2", outcome.first, name) } }.toTypedArray())
    }

    /** The same when it is the only persona: the store opens, so the app can offer a way on. */
    @Test
    fun aDamagedKeyThatIsTheOnlyOneStillOpens(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = damages.map { (name, damage) -> name to launches(35, 1, damage) }

        assertAll(*outcomes.map { (name, outcome) -> { assertEquals("opens with 0 of 1", outcome.first, name) } }.toTypedArray())
    }

    /** A fault the Keystore calls temporary fails the open, with one key met by it and every other well. */
    @Test
    fun aFaultTheKeystoreCallsTemporaryFailsTheOpen(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val temporary = mapOf<String, Pair<Int, () -> Exception>>(
            "SECURE_HW_BUSY" to (33 to { AospKeystore.signFailure(AospKeystore.SECURE_HW_BUSY) }),
            "LOCKED" to (33 to { AospKeystore.signFailure(AospKeystore.LOCKED) }),
            "BackendBusyException" to (31 to { BackendBusyException(100) }),
            "UserNotAuthenticatedException" to (31 to { UserNotAuthenticatedException() }),
        )
        val outcomes = temporary.map { (name, fault) ->
            name to launches(fault.first, 2) { rig, first ->
                val alias = rig.signingAlias(first)
                val before = snapshot()
                damage(alias, fault.second)
                rig.recover = before
            }
        }

        assertAll(*outcomes.map { (name, outcome) -> { assertEquals(REFUSED_AND_BACK, outcome, name) } }.toTypedArray())
    }

    /** A cancellation met while a key is read is thrown on: it is neither the key's fault nor the Keystore's. */
    @Test
    fun aCancellationIsNotAFault(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        rig.keystore.signFault = { CancellationException("rig") }
        val signing = thrownBy { rig.open().personaKey(key.handle) }
        rig.keystore.signFault = null
        rig.keystore.damage(rig.sealingAlias(key.handle)) { CancellationException("rig") }
        val sealing = thrownBy { rig.open().personaKey(key.handle) }

        assertAll(
            { assertIs<CancellationException>(signing, "signing: $signing") },
            { assertIs<CancellationException>(sealing, "agreeing: $sealing") },
        )
    }

    /** A healthy launch makes no key. */
    @Test
    fun aHealthyLaunchMakesNoKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val durable = InMemoryDurableStore()
        PersonaStore.open(durable, rig.open()).let { store -> repeat(2) { store.mint(Random(it)) } }
        val made = rig.keystore.generatedAliases.size
        val opened = PersonaStore.open(durable, rig.open()).personas().size

        assertAll(
            { assertEquals(2, opened, "both open") },
            { assertEquals(made, rig.keystore.generatedAliases.size, "and no key was made") },
        )
    }

    /**
     * However many keys the Keystore refuses without saying why, one open makes one throwaway key, through a
     * store that lists passkey origins too, and the next open makes another. Nothing of it is left.
     */
    @Test
    fun oneOpenMakesOneThrowawayKeyAndLeavesNothingOfIt(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val durable = InMemoryDurableStore()
        val minted = PersonaStore.open(durable, rig.open()).let { store -> List(3) { store.mint(Random(it)) } }
        minted.take(2).forEach { persona -> rig.keystore.damage(rig.signingAlias(persona.key.handle)) { NullPointerException() } }
        val held = rig.keystore.aliases().toSet()
        val opened = List(2) {
            val before = rig.keystore.generatedAliases.size
            val personas = PersonaStore.open(durable, rig.open()).personas().size
            personas to rig.keystore.generatedAliases.drop(before)
        }
        val before = rig.keystore.generatedAliases.size
        PersonaStore.open(durable, rig.open().acceptingPasskeyOrigins(ORIGINS))
        val listing = rig.keystore.generatedAliases.drop(before)

        assertAll(
            { assertEquals(List(2) { 1 to rig.probeAliases }, opened, "each open hides the two, on one throwaway key's two halves") },
            { assertEquals(rig.probeAliases, listing, "and so does one through a store that lists origins") },
            { assertEquals(held, rig.keystore.aliases().toSet(), "the Keystore holds what it held") },
            { assertFalse(rig.probeMarker.exists(), "and no marker is left") },
        )
    }

    /** A fault that names the key makes no throwaway key, and neither does one the Keystore calls temporary. */
    @Test
    fun aFaultTheKeystoreExplainsMakesNoThrowawayKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val made = listOf(AospKeystore.VALUE_CORRUPTED, AospKeystore.KEY_NOT_FOUND, AospKeystore.SECURE_HW_BUSY, AospKeystore.LOCKED).map { code ->
            val rig = Rig(sdk = 33)
            val key = rig.open().newPersonaKey()
            rig.keystore.damage(rig.signingAlias(key.handle)) { AospKeystore.signFailure(code) }
            thrownBy { rig.open().personaKey(key.handle) }?.let { it::class.simpleName } to rig.keystore.generatedAliases.size
        }

        assertEquals(
            List(2) { "KeyReadFault" to 2 } + List(2) { "PersonaKeyStoreUnavailableException" to 2 },
            made,
            "only the persona key's own two halves were ever made",
        )
    }

    /** A throwaway key a crash left goes at the next launch's first listing, and a forget of everything takes it too. */
    @Test
    fun aThrowawayKeyACrashLeftIsDeleted(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = listOf<Pair<String, suspend (DeviceKeyStore) -> Unit>>(
            "a listing" to { it.personaKeyHandles() },
            "a forget of everything" to { it.forget() },
        ).map { (name, call) ->
            val rig = Rig()
            rig.plantProbe()
            call(rig.open())
            name to (rig.probeAliases.count(rig.keystore::holds) to rig.probeMarker.exists())
        }

        assertAll(*outcomes.map { (name, left) -> { assertEquals(0 to false, left, name) } }.toTypedArray())
    }

    /** What a crash left does not stop the next throwaway key, which replaces it. */
    @Test
    fun aThrowawayKeyIsMadeOverOneACrashLeft(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        rig.keystore.damage(rig.signingAlias(key.handle)) { NullPointerException() }
        rig.plantProbe()
        rig.keystore.damage(rig.probeAliases.first()) { NullPointerException() }
        // No listing first, which would delete it.
        val read = thrownBy { rig.open().personaKey(key.handle) }

        assertAll(
            { assertIs<IllegalStateException>(read, "the new throwaway key works, so the key is to blame: $read") },
            { assertEquals(0, rig.probeAliases.count(rig.keystore::holds), "and both are gone") },
        )
    }

    /** A Keystore that cannot delete the throwaway key is not working: the open fails, and a later launch cleans up. */
    @Test
    fun aThrowawayKeyThatCannotBeDeletedFailsTheOpenAndGoesLater(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val durable = InMemoryDurableStore()
        val damaged = PersonaStore.open(durable, rig.open()).let { store -> List(2) { store.mint(Random(it)) } }.first()
        rig.keystore.damage(rig.signingAlias(damaged.key.handle)) { NullPointerException() }
        rig.keystore.deleteFault = { ProviderException("rig") }
        val during = open(durable, rig, 2)
        val left = rig.probeAliases.count(rig.keystore::holds) to rig.probeMarker.exists()
        rig.keystore.deleteFault = null
        rig.open().personaKeyHandles()
        val leftAfter = rig.probeAliases.count(rig.keystore::holds) to rig.probeMarker.exists()

        assertAll(
            { assertEquals("throws PersonaKeyStoreUnavailableException", during, "the open fails") },
            { assertEquals(2 to true, left, "with the key left and marked") },
            { assertEquals(0 to false, leftAfter, "and the next launch deletes both") },
        )
    }

    /** With nowhere to note the throwaway key, none is made, and the store's storage is what failed. */
    @Test
    fun aThrowawayKeyThatCannotBeMarkedIsNotMade(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        var full = false
        val rig = Rig(beforeMarker = { if (full) throw IOException("rig: the disk is full") })
        val key = rig.open().newPersonaKey()
        rig.keystore.damage(rig.signingAlias(key.handle)) { NullPointerException() }
        full = true
        val read = thrownBy { rig.open().personaKey(key.handle) }

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(read, "personaKey: $read") },
            { assertEquals(2, rig.keystore.generatedAliases.size, "only the persona key's two halves were made") },
        )
    }

    /** A cancellation met while the throwaway key is used is thrown on, with the key deleted. */
    @Test
    fun aCancelledThrowawayKeyIsDeleted(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        rig.keystore.damage(rig.signingAlias(key.handle)) { NullPointerException() }
        rig.keystore.onChange = {
            if (rig.keystore.holds(rig.probeAliases.last())) rig.keystore.signFault = { CancellationException("rig") }
        }
        val read = thrownBy { rig.open().personaKey(key.handle) }

        assertAll(
            { assertIs<CancellationException>(read, "personaKey: $read") },
            { assertEquals(0 to false, rig.probeAliases.count(rig.keystore::holds) to rig.probeMarker.exists(), "nothing is left") },
        )
    }

    /**
     * Two stores asking at once take turns. The second starts while the first is between its throwaway
     * key's halves, and the first goes on only once the second is parked or has finished. Not taking turns,
     * the second would delete the first's key under it.
     */
    @Test
    fun twoStoresAskingAtOnceTakeTurns() {
        val rig = Rig()
        val key = runBlocking { rig.open().newPersonaKey() }
        rig.keystore.damage(rig.signingAlias(key.handle)) { NullPointerException() }
        val before = rig.keystore.generatedAliases.size
        val second = AtomicReference<Throwable?>()
        val other = thread(start = false, isDaemon = true) { runBlocking { second.set(thrownBy { rig.open().personaKey(key.handle) }) } }
        val started = AtomicBoolean(false)
        rig.keystore.onChange = {
            if (rig.keystore.holds(rig.probeAliases.first()) && started.compareAndSet(false, true)) {
                other.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REAL_TIME_SECONDS)
                while (other.state !in PARKED && System.nanoTime() < deadline) Thread.sleep(5)
            }
        }
        val first = runBlocking { thrownBy { rig.open().personaKey(key.handle) } }
        other.join(TimeUnit.SECONDS.toMillis(REAL_TIME_SECONDS))

        assertAll(
            { assertTrue(started.get(), "precondition: the second began during the first's") },
            { assertIs<IllegalStateException>(first, "the first blames the key: $first") },
            { assertIs<IllegalStateException>(second.get(), "the second blames the key: ${second.get()}") },
            { assertEquals(rig.probeAliases + rig.probeAliases, rig.keystore.generatedAliases.drop(before), "one whole throwaway key, then the other") },
        )
    }

    /** A throwaway key another process is using is not taken for one a crash left, and its listing does not wait. */
    @Test
    fun aThrowawayKeyInUseIsNotSwept(): Unit = runBlocking {
        val rig = Rig()
        rig.plantProbe()
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // ALLOW-selfSkipGate: this test's own classpath, which the other process runs the holder from.
        val classpath = System.getProperty("java.class.path")
        val lock = File(rig.directory, AndroidKeystorePersonaKeys.PROBE_LOCK).path
        val child = ProcessBuilder(java, "-cp", classpath, PersonaLockFileHolder::class.java.name, lock)
            .redirectError(File(rig.directory, "child.err"))
            .start()
        try {
            val lines = child.inputStream.bufferedReader()
            val locked = generateSequence(lines::readLine).firstOrNull { it.startsWith(PROTOCOL) }
            // A listing that waited would block in the file lock, where no coroutine timeout reaches it.
            val answered = CountDownLatch(1)
            thread(isDaemon = true) { if (!answered.await(REAL_TIME_SECONDS, TimeUnit.SECONDS)) child.destroyForcibly() }
            rig.open().personaKeyHandles()
            answered.countDown()
            val left = rig.probeAliases.count(rig.keystore::holds) to rig.probeMarker.exists()

            assertAll(
                { assertEquals("$PROTOCOL LOCKED", locked, "rig: the other process holds the lock") },
                { assertEquals(2 to true, left, "its key and marker stay") },
                { assertTrue(child.isAlive, "and the listing did not wait for it") },
            )
        } finally {
            child.destroyForcibly()
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** What a damaged key answers: the ways the Keystore says so, and ways it does not. */
    private val damages = mapOf<String, FakeKeystore.(Launch, PersonaKeyHandle) -> Unit>(
        "VALUE_CORRUPTED, which blames the key" to { rig, key -> damage(rig.signingAlias(key)) { AospKeystore.signFailure(AospKeystore.VALUE_CORRUPTED) } },
        "permanently invalidated" to { rig, key -> damage(rig.signingAlias(key)) { KeyPermanentlyInvalidatedException() } },
        "a key blob the Keystore cannot use" to { rig, key -> damage(rig.signingAlias(key)) { AospKeystore.signFailure(AospKeystore.INVALID_KEY_BLOB) } },
        "SYSTEM_ERROR for one key" to { rig, key -> damage(rig.signingAlias(key)) { AospKeystore.signFailure(AospKeystore.SYSTEM_ERROR) } },
        "a NullPointerException for one key" to { rig, key -> damage(rig.signingAlias(key)) { NullPointerException() } },
        "UnrecoverableKeyException agreeing" to { rig, key -> damage(rig.sealingAlias(key)) { UnrecoverableKeyException("rig") } },
        "a ProviderException agreeing" to { rig, key -> damage(rig.sealingAlias(key)) { ProviderException("rig") } },
        "its sealing key gone" to { rig, key -> delete(rig.sealingAlias(key)) },
        "its signing key gone" to { rig, key -> delete(rig.signingAlias(key)) },
    )

    /** One rig and how to undo its fault, when clearing the Keystore's faults does not. */
    private class Launch(val rig: Rig) {
        var recover: () -> Unit = {}

        fun signingAlias(handle: PersonaKeyHandle) = rig.signingAlias(handle)

        fun sealingAlias(handle: PersonaKeyHandle) = rig.sealingAlias(handle)
    }

    /**
     * [personas] minted, [fault] put on the Keystore, one launch, the fault taken off, and one more: what
     * each launch did.
     */
    private suspend fun launches(sdk: Int, personas: Int, fault: FakeKeystore.(Launch, PersonaKeyHandle) -> Unit): Pair<String, String> {
        val rig = Rig(sdk = sdk)
        val durable = InMemoryDurableStore()
        val minted = PersonaStore.open(durable, rig.open()).let { store -> List(personas) { store.mint(Random(it)) } }
        val launch = Launch(rig)
        rig.keystore.fault(launch, minted.first().key.handle)
        val during = open(durable, rig, personas)
        with(rig.keystore) {
            down = null
            loadFault = null
            signFault = null
            certificateLost = false
        }
        launch.recover()
        return during to open(durable, rig, personas)
    }

    private suspend fun open(durable: InMemoryDurableStore, rig: Rig, of: Int): String {
        var opened: PersonaStore? = null
        val thrown = thrownBy { opened = PersonaStore.open(durable, rig.open()) }
        return if (thrown == null) "opens with ${opened?.personas()?.size} of $of" else "throws ${thrown::class.simpleName}"
    }

    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: Throwable) {
        // A test of what is thrown, a cancellation included; nothing here cancels the test itself.
        e
    }

    private val Rig.probeAliases: List<String> get() = listOf("$alias:probe-signing", "$alias:probe-sealing")

    private val Rig.probeMarker: File get() = File(directory, AndroidKeystorePersonaKeys.PROBE_MARKER)

    /** A throwaway key and its marker, as a crash in the middle of one leaves them. */
    private fun Rig.plantProbe() {
        keystore.generate(probeAliases.first())
        keystore.generateSealing(probeAliases.last())
        check(probeMarker.createNewFile()) { "rig: a marker was already there" }
    }

    private companion object {
        const val REAL_TIME_SECONDS = 20L
        val PARKED = setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.BLOCKED, Thread.State.TERMINATED)
        val ORIGINS = setOf(PasskeyOrigin.androidApp(ByteArray(32)))
        val REFUSED_AND_BACK = "throws PersonaKeyStoreUnavailableException" to "opens with 2 of 2"
    }
}
