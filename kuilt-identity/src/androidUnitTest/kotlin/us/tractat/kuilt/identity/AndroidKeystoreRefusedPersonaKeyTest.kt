package us.tractat.kuilt.identity

import android.security.keystore.BackendBusyException
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.tractat.kuilt.identity.AndroidKeystorePersonaKeyStoreTest.Rig
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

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

    private companion object {
        val REFUSED_AND_BACK = "throws PersonaKeyStoreUnavailableException" to "opens with 2 of 2"
    }
}
