package us.tractat.kuilt.conformance

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.kotlincrypto.hash.sha2.SHA256
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaKeyHandle
import us.tractat.kuilt.identity.PersonaKeyStore
import us.tractat.kuilt.identity.SignedNext
import us.tractat.kuilt.identity.StatementHash
import us.tractat.kuilt.identity.StatementSignature
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reusable contract test suite for [PersonaKeyStore] implementations.
 *
 * A persona key signs a chain: seq 1, 2, 3, …, each statement naming the hash of the one before. The
 * store's job is to keep the key and the chain's head together, so that the next statement always
 * follows the last one this device let go of, across a restart, a failed write and a restore from
 * backup, and so that two callers in one process never take the same seq. Every [Test] here is a
 * required invariant of that contract.
 *
 * Subclass and implement [newFixture]. Lives in `commonMain` of `:kuilt-conformance`, beside
 * [DeviceKeyStoreConformanceSuite], so every store subclasses it from its own test source set.
 *
 * ## What the suite rests on, and checks
 *
 * - **A reopen crosses a handle boundary.** The properties that reopen assert the reopened store is a
 *   different object, so a fixture that returned its cached store reds rather than passes.
 * - **Every rig says whether it fired.** [PersonaKeyStoreFixture.failNextWrite] is checked by the
 *   throw it must cause *after* `compose` ran, and the restore by a head that had moved past the
 *   backup before it was put back.
 * - **The suite composes its own layouts**, so it can read the seq and `prev` each one was composed
 *   at, and checks `prev` against SHA-256 of the previous layout it computes itself.
 *
 * ## What it cannot detect
 *
 * Two processes on one key: the suite runs in one process, and a cross-process lock is each platform
 * store's own test. And that a write reached stable storage rather than the operating system's
 * cache, as [DeviceKeyStoreConformanceSuite] says for the same reason.
 */
public abstract class PersonaKeyStoreConformanceSuite {

    /** Returns a fixture over a **fresh medium**, sharing nothing with any fixture returned before. */
    protected abstract suspend fun newFixture(): PersonaKeyStoreFixture

    // ── Keys and handles ─────────────────────────────────────────────────────

    /** A new key gets a handle no other key has, in the documented shape, and the store lists it. */
    @Test
    public fun newKeyHasAFreshRandomHandle(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val store = newFixture().newStore()
        val keys = List(KEYS) { store.newPersonaKey() }
        val handles = keys.map { it.handle }
        val listed = store.personaKeyHandles()

        assertAll(
            { assertEquals(KEYS, handles.toSet().size, "every key has its own handle") },
            { assertTrue(handles.all { HANDLE_SHAPE.matches(it.value) }, "a handle is 32 lowercase hex characters: $handles") },
            { assertEquals(handles.toSet(), listed.toSet(), "the store lists every handle it keeps") },
            { assertEquals(KEYS, keys.map { it.id }.toSet().size, "every key is its own key") },
        )
    }

    /** A key kept under a handle comes back after a restart, and signs for the name it had before. */
    @Test
    public fun keyReadsBackAfterReopenAndSignsForTheSameName(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.newStore()
        val made = store.newPersonaKey()

        val reopened = fixture.reopen()
        val back = assertNotNull(reopened.personaKey(made.handle), "the key is kept under its handle")
        val signed = back.signNext(composer(), ::wireOf)
        val verifies = made.id.verify(signed.layout, signed.signature.value)
        val listed = reopened.personaKeyHandles()

        assertAll(
            { assertNotSame(store, reopened, "precondition: the reopen is a new store") },
            { assertEquals(made.id, back.id, "the same key comes back") },
            { assertEquals(made.sealingKey, back.sealingKey, "with the same sealing key") },
            { assertEquals(made.id, signed.signature.signer, "and it signs for that name") },
            { assertTrue(verifies, "with a signature its name verifies") },
            { assertEquals(listOf(made.handle), listed, "the reopened store lists the handle") },
        )
    }

    /** The sealing key is a key of its own: never the signing key's point, never another key's. */
    @Test
    public fun sealingKeyIsDistinctFromTheSigningKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val store = newFixture().newStore()
        val keys = List(KEYS) { store.newPersonaKey() }
        val signingPoints = keys.map { it.id.compressedPoint().toList() }.toSet()
        val sealingPoints = keys.map { it.sealingKey.compressedPoint().toList() }

        assertAll(
            { assertTrue(sealingPoints.none { it in signingPoints }, "no sealing key is any signing key") },
            { assertEquals(KEYS, sealingPoints.toSet().size, "every key has its own sealing key") },
        )
    }

    /** Forgetting one handle erases that key and its head and leaves every other key as it was. */
    @Test
    public fun forgettingOneHandleLeavesTheOthers(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.newStore()
        val gone = store.newPersonaKey()
        val kept = store.newPersonaKey()
        gone.signNext(composer(), ::wireOf)
        val keptHead = kept.signNext(composer(), ::wireOf)

        store.forgetPersonaKey(gone.handle)
        store.forgetPersonaKey(gone.handle)
        val reopened = fixture.reopen()
        val keptBack = assertNotNull(reopened.personaKey(kept.handle), "the other key is kept")
        val goneHere = store.personaKey(gone.handle)
        val goneAfterRestart = reopened.personaKey(gone.handle)
        val listed = reopened.personaKeyHandles()
        val keptBackHead = keptBack.lastSigned()
        val goneSigns = thrownBy { gone.signNext(composer(), ::wireOf) }

        assertAll(
            { assertNull(goneHere, "the forgotten handle names nothing") },
            { assertNull(goneAfterRestart, "nor after a restart") },
            { assertEquals(listOf(kept.handle), listed, "only the other handle is listed") },
            { assertEquals(kept.id, keptBack.id, "the other key is the same key") },
            { assertContentEquals(wireOf(keptHead), keptBackHead, "with its head") },
            { assertIs<IllegalStateException>(goneSigns, "a forgotten key signs no next statement") },
        )
    }

    // ── The chain ────────────────────────────────────────────────────────────

    /** Each statement takes the next seq and names the hash of the layout before it, across a restart. */
    @Test
    public fun signNextTakesConsecutiveSeqAndChainsPrev(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val key = fixture.newStore().newPersonaKey()
        val calls = mutableListOf<Composed>()
        val before = key.lastSigned()
        val first = key.signNext(composer(calls), ::wireOf)
        val second = key.signNext(composer(calls), ::wireOf)
        val back = assertNotNull(fixture.reopen().personaKey(key.handle))
        val third = back.signNext(composer(calls), ::wireOf)
        val head = back.lastSigned()

        assertAll(
            { assertNull(before, "a new key has no head") },
            { assertEquals(listOf(1L, 2L, 3L), calls.map { it.seq }, "seqs run 1, 2, 3") },
            { assertNull(calls[0].prev, "the first statement has no prev") },
            { assertEquals(hashOf(first.layout), calls[1].prev, "the second names the first's layout hash") },
            { assertEquals(hashOf(second.layout), calls[2].prev, "the third names the second's, after a restart") },
            { assertContentEquals(wireOf(third), head, "the head is the last statement's wire") },
            { assertContentEquals(calls[2].layout, third.layout, "signNext returns the layout compose made") },
        )
    }

    /** A restore from backup rewinds the key and its head together, and the chain resumes from there. */
    @Test
    public fun headAndKeyRestoreTogether(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val key = fixture.newStore().newPersonaKey()
        val calls = mutableListOf<Composed>()
        val atBackup = key.signNext(composer(calls), ::wireOf)
        val backup = fixture.snapshot()
        key.signNext(composer(calls), ::wireOf)
        val moved = key.signNext(composer(calls), ::wireOf)
        val headBeforeRestore = key.lastSigned()

        backup.restore()
        val back = assertNotNull(fixture.reopen().personaKey(key.handle), "the restored backup holds the key")
        val restoredHead = back.lastSigned()
        back.signNext(composer(calls), ::wireOf)

        assertAll(
            { assertContentEquals(wireOf(moved), headBeforeRestore, "precondition: the head moved past the backup") },
            { assertEquals(key.id, back.id, "the key comes back with the backup") },
            { assertContentEquals(wireOf(atBackup), restoredHead, "and its head is the backup's") },
            { assertEquals(2L, calls.last().seq, "the next statement takes the backup's seq + 1") },
            { assertEquals(hashOf(atBackup.layout), calls.last().prev, "and names the backup's head") },
        )
    }

    /** A head that cannot be written returns no statement, and leaves the head where it was. */
    @Test
    public fun failedHeadWriteReturnsNoStatement(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val key = fixture.newStore().newPersonaKey()
        val calls = mutableListOf<Composed>()
        val kept = key.signNext(composer(calls), ::wireOf)

        fixture.failNextWrite()
        val failure = thrownBy { key.signNext(composer(calls), ::wireOf) }
        val headAfter = key.lastSigned()
        val headAfterRestart = assertNotNull(fixture.reopen().personaKey(key.handle)).lastSigned()
        key.signNext(composer(calls), ::wireOf)

        assertAll(
            { assertNotNull(failure, "the failed write throws out of signNext") },
            { assertEquals(listOf(1L, 2L), calls.take(2).map { it.seq }, "precondition: compose ran before the write failed") },
            { assertContentEquals(wireOf(kept), headAfter, "the head is unchanged") },
            { assertContentEquals(wireOf(kept), headAfterRestart, "and so after a restart") },
            { assertEquals(2L, calls.last().seq, "the next statement takes the seq the failed one did not keep") },
            { assertEquals(hashOf(kept.layout), calls.last().prev, "and names the last kept statement") },
        )
    }

    /** Callers racing on one key in one process each get their own seq, in a single chain. */
    @Test
    public fun concurrentSignNextInOneProcessNeverSharesASeq(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val store = newFixture().newStore()
        val made = store.newPersonaKey()
        // Three handles on one key: the lock is the key's, not one object's.
        val views = listOf(made, assertNotNull(store.personaKey(made.handle)), assertNotNull(store.personaKey(made.handle)))
        val start = CompletableDeferred<Unit>()
        val calls = mutableListOf<Composed>()
        var inCompose = 0
        var overlaps = 0
        val signed = List(CALLERS) { index ->
            async {
                start.await()
                views[index % views.size].signNext(
                    { seq, prev ->
                        if (++inCompose > 1) overlaps++
                        yield()
                        inCompose--
                        layoutAt(seq, prev).also { calls += Composed(seq, prev, it) }
                    },
                    ::wireOf,
                )
            }
        }
        start.complete(Unit)
        val results = signed.awaitAll()
        val bySeq = calls.sortedBy { it.seq }
        val head = made.lastSigned()

        assertAll(
            { assertEquals(0, overlaps, "no two composes ran at once") },
            { assertEquals((1L..CALLERS).toList(), bySeq.map { it.seq }, "every seq from 1 to $CALLERS once") },
            { assertTrue(bySeq.zipWithNext().all { (a, b) -> b.prev == hashOf(a.layout) }, "one chain, each naming the one before") },
            { assertEquals(CALLERS, results.map { it.layout.toList() }.toSet().size, "every caller got its own statement") },
            { assertContentEquals(wireOf(bySeq.last().layout, results), head, "the head is the highest seq's") },
        )
    }

    // ── Beside the device key ────────────────────────────────────────────────

    /**
     * Making, signing with and forgetting persona keys leaves the device's own key as it was, and no
     * persona key is the device key.
     *
     * Bites where [PersonaKeyStoreFixture.deviceKeyStore] shares the persona keys' medium, as a
     * platform store does; over an in-memory pair it passes by construction until the two stores fold
     * into one.
     */
    @Test
    public fun deviceKeyIsUntouchedByPersonaKeys(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.newStore()
        val devices = fixture.deviceKeyStore()
        val device = devices.deviceKey()
        val keys = List(KEYS) { store.newPersonaKey() }
        keys.forEach { it.signNext(composer(), ::wireOf) }
        store.forgetPersonaKey(keys.first().handle)
        val after = devices.deviceKey()
        val stillSigns = device.id.verify(MESSAGE, after.sign(MESSAGE))

        assertAll(
            { assertEquals(device.id, after.id, "the device key is the same key") },
            { assertTrue(keys.none { it.id == device.id }, "no persona key is the device key") },
            { assertTrue(keys.none { it.sealingKey.compressedPoint().contentEquals(device.id.compressedPoint()) }, "nor its sealing key") },
            { assertTrue(stillSigns, "the device key still signs for its name") },
        )
    }

    /**
     * Forgetting every handle erases every persona key and head: none listed, none readable, none back
     * after a restart, and a key handed out before signs nothing more. Joins
     * [DeviceKeyStoreConformanceSuite]'s `forget` properties when the two stores fold into one.
     */
    @Test
    public fun forgetErasesEveryPersonaKeyAndHead(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.newStore()
        val keys = List(KEYS) { store.newPersonaKey() }
        keys.forEach { it.signNext(composer(), ::wireOf) }
        val listedBefore = store.personaKeyHandles().toSet()

        store.personaKeyHandles().forEach { store.forgetPersonaKey(it) }
        val reopened = fixture.reopen()
        val listedAfter = store.personaKeyHandles()
        val listedAfterRestart = reopened.personaKeyHandles()
        val namedAfter = keys.mapNotNull { reopened.personaKey(it.handle) }
        val headsAfter = keys.map { it.lastSigned() }
        val signsAfter = keys.map { thrownBy { it.signNext(composer(), ::wireOf) } }

        assertAll(
            { assertEquals(keys.map { it.handle }.toSet(), listedBefore, "precondition: every key was listed") },
            { assertEquals(emptyList(), listedAfter, "no handle is listed") },
            { assertEquals(emptyList(), listedAfterRestart, "nor after a restart") },
            { assertEquals(emptyList(), namedAfter, "no handle names a key") },
            { assertTrue(headsAfter.all { it == null }, "no head is left") },
            { assertTrue(signsAfter.all { it is IllegalStateException }, "no key handed out signs a next statement: $signsAfter") },
        )
    }

    /**
     * A layout that is not a persona statement's is refused, and costs the key nothing: [PersonaDeviceKey.signNext]
     * is public, so this is what keeps it from signing an admission proof or a grant.
     */
    @Test
    public fun signNextRefusesALayoutThatIsNotAPersonaStatement(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val key = newFixture().newStore().newPersonaKey()
        val calls = mutableListOf<Composed>()
        val refused = thrownBy { key.signNext({ seq, prev -> layoutAt(seq, prev, tag = "kuilt/grant").also { calls += Composed(seq, prev, it) } }, ::wireOf) }
        val head = key.lastSigned()
        key.signNext(composer(calls), ::wireOf)

        assertAll(
            { assertIs<IllegalArgumentException>(refused, "a non-persona layout is refused") },
            { assertNull(head, "and leaves no head") },
            { assertEquals(listOf(1L, 1L), calls.map { it.seq }, "and spends no seq") },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** One `compose` call: the seq and `prev` it was handed, and the layout it returned. */
    private class Composed(val seq: Long, val prev: StatementHash?, val layout: ByteArray)

    /** A `compose` that records each call in [calls]. */
    private fun composer(calls: MutableList<Composed> = mutableListOf()): suspend (Long, StatementHash?) -> ByteArray =
        { seq, prev -> layoutAt(seq, prev).also { calls += Composed(seq, prev, it) } }

    /**
     * A persona-tagged layout carrying [seq] and [prev]: `u16 tag length ‖ tag ‖ version ‖ (u16 length
     * ‖ field)…`, the header every persona statement opens with. Its tag is one no real statement
     * uses, so nothing here can be mistaken for one.
     */
    private fun layoutAt(seq: Long, prev: StatementHash?, tag: String = SUITE_TAG): ByteArray {
        val fields = listOf(ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (Long.SIZE_BYTES - 1 - it))).toByte() }, prev?.bytes ?: ByteArray(0))
        val out = mutableListOf<Byte>()
        fun u16(value: Int) { out += (value ushr 8).toByte(); out += value.toByte() }
        u16(tag.length)
        tag.forEach { out += it.code.toByte() }
        out += 1
        fields.forEach { field -> u16(field.size); field.forEach { out += it } }
        return out.toByteArray()
    }

    /** What a `wire` might build: the layout, then the signer's point and the signature. */
    private fun wireOf(layout: ByteArray, signature: StatementSignature): ByteArray =
        layout + signature.signer.compressedPoint() + signature.value

    private fun wireOf(signed: SignedNext): ByteArray = wireOf(signed.layout, signed.signature)

    private fun wireOf(layout: ByteArray, among: List<SignedNext>): ByteArray =
        wireOf(among.single { it.layout.contentEquals(layout) })

    private fun hashOf(layout: ByteArray): StatementHash = StatementHash(SHA256().digest(layout))

    /** What [block] threw, or `null` if it returned. Cancellation of this test is never a verdict. */
    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        e
    }

    private companion object {
        const val KEYS = 3
        const val CALLERS = 12
        const val SUITE_TAG = "kuilt/persona-conformance"
        val HANDLE_SHAPE = Regex("[0-9a-f]{32}")
        val MESSAGE = "signed by the device key".encodeToByteArray()
    }
}

/**
 * How a [PersonaKeyStoreConformanceSuite] reaches the store under test and its medium.
 *
 * Every hook is required. A store with no medium to fail or back up has no business in this suite:
 * the head's whole point is to survive a restart, a failed write and a restore.
 */
public interface PersonaKeyStoreFixture {
    /** The first store over this fixture's fresh medium. */
    public suspend fun newStore(): PersonaKeyStore

    /** A **new** store over the same medium, as after the app restarts. Never the store returned before. */
    public suspend fun reopen(): PersonaKeyStore

    /** A backup of the whole medium as it is now, which [PersonaKeyStoreBackup.restore] puts back. */
    public suspend fun snapshot(): PersonaKeyStoreBackup

    /**
     * Makes the medium's next write fail, as a full disk or a refused Keychain update would: the
     * write throws and leaves the medium as it was. Only the next write; the one after succeeds.
     */
    public fun failNextWrite()

    /**
     * The device's own key store, kept on the same medium as the persona keys where the platform keeps
     * them together; for a store kept apart, the device store it is deployed beside.
     */
    public suspend fun deviceKeyStore(): DeviceKeyStore
}

/** A backup taken by [PersonaKeyStoreFixture.snapshot]. */
public fun interface PersonaKeyStoreBackup {
    /** Puts the medium back as it was when the backup was taken. Open stores see it after a reopen. */
    public suspend fun restore()
}
