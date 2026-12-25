package us.tractat.kuilt.conformance

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.kotlincrypto.hash.sha2.SHA256
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaKeyHandle
import us.tractat.kuilt.identity.PersonaKeyStore
import us.tractat.kuilt.identity.PersonaKeyStoreUnavailableException
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.SignedNext
import us.tractat.kuilt.identity.StatementHash
import us.tractat.kuilt.identity.StatementSignature
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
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
 * The persona keys' half of the [DeviceKeyStore] contract: every [DeviceKeyStore] is a
 * [PersonaKeyStore], and [DeviceKeyStoreConformanceSuite] extends this suite, so every store that runs
 * the device-key properties runs these too.
 *
 * A persona key signs a chain: seq 1, 2, 3, …, each statement naming the hash of the one before. The
 * store's job is to keep the key and the chain's head together, so that the next statement always
 * follows the last one this device let go of, across a restart, a failed write and a restore from
 * backup, and so that two callers in one process never take the same seq. Every [Test] here is a
 * required invariant of that contract.
 *
 * Not subclassed on its own: its constructor is internal, so a store reaches these properties only
 * through [DeviceKeyStoreConformanceSuite] and cannot run one half of the contract without the other.
 * The subclass implements [newPersonaFixture] beside the device suite's own fixture.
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
 * - **Two processes on one key.** The suite runs in one process, and a cross-process lock is each
 *   platform store's own test.
 * - **Races that need two threads.** Every property runs on `runTest`'s single-threaded scheduler,
 *   so callers interleave only at suspension points. A gate whose check and claim are not atomic
 *   passes here; a real-thread stress test of the store is its own job.
 * - **A head split across two writes when the rig hits the first.** [PersonaKeyStoreFixture.failNextWrite]
 *   fails one write. A store that writes the key record and the head separately, and fails on the
 *   first, still leaves the old head; only a failure on the second would show the split, and the rig
 *   cannot pick which.
 * - **That a write reached stable storage** rather than the operating system's cache, as
 *   [DeviceKeyStoreConformanceSuite] says for the same reason.
 */
public abstract class PersonaKeyStoreConformanceSuite internal constructor() {

    /** Returns a fixture over a **fresh medium**, sharing nothing with any fixture returned before. */
    protected abstract suspend fun newPersonaFixture(): PersonaKeyStoreFixture

    // ── Keys and handles ─────────────────────────────────────────────────────

    /** A new key gets a handle no other key has, in the documented shape, and the store lists it. */
    @Test
    public fun newKeyHasAFreshRandomHandle(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val store = newPersonaFixture().newStore()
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
        val fixture = newPersonaFixture()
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
        val store = newPersonaFixture().newStore()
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
        val fixture = newPersonaFixture()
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

    /**
     * A record that fails its read-back is refused, never replaced: it is still listed, left as it is
     * across restarts, and [PersonaKeyStore.forgetPersonaKey] removes it. The other keys are untouched.
     */
    @Test
    public fun damagedKeyRecordIsRefusedListedKeptAndForgettable(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val damaged = store.newPersonaKey()
        damaged.signNext(composer(), ::wireOf)
        val other = store.newPersonaKey()
        val control = fixture.reopen().personaKey(damaged.handle)?.id

        fixture.damageKey(damaged.handle)
        val refused = thrownBy { fixture.reopen().personaKey(damaged.handle) }
        val listedWhileDamaged = fixture.reopen().personaKeyHandles().toSet()
        val refusedAgain = thrownBy { fixture.reopen().personaKey(damaged.handle) }
        val otherBack = fixture.reopen().personaKey(other.handle)?.id
        fixture.reopen().forgetPersonaKey(damaged.handle)
        val afterForget = fixture.reopen()
        val forgottenRead = thrownBy { assertNull(afterForget.personaKey(damaged.handle)) }
        val listedAfterForget = afterForget.personaKeyHandles().toSet()

        assertAll(
            { assertEquals(damaged.id, control, "precondition: before the damage the record read back") },
            { assertIs<IllegalStateException>(refused, "a damaged record is refused") },
            { assertEquals(setOf(damaged.handle, other.handle), listedWhileDamaged, "and still listed") },
            { assertIs<IllegalStateException>(refusedAgain, "and left as it is: refused again, never replaced") },
            { assertEquals(other.id, otherBack, "the other key is untouched") },
            { assertNull(forgottenRead, "forgetting removes it: the handle then names nothing") },
            { assertEquals(setOf(other.handle), listedAfterForget, "and it is no longer listed") },
        )
    }

    /**
     * A record that is there and that the store cannot read is refused with [IllegalStateException], from
     * [PersonaKeyStore.personaKey] and from a key already handed out's [PersonaDeviceKey.lastSigned]:
     * the exception a persona store catches to hide that one persona and open the rest. It is still
     * listed, [PersonaKeyStore.forgetPersonaKey] removes it, and the other keys are untouched.
     *
     * Any other exception type is the failure this checks for: a file store's `IOException`, say, which
     * passes the persona store's catch and stops every persona on the device opening.
     */
    @Test
    public fun unreadableKeyRecordIsRefusedWithIllegalStateListedAndForgettable(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val unreadable = store.newPersonaKey()
        unreadable.signNext(composer(), ::wireOf)
        val other = store.newPersonaKey()
        val held = assertNotNull(fixture.reopen().personaKey(unreadable.handle), "precondition: before the rig the record read back")
        val headBefore = held.lastSigned()

        fixture.makeUnreadable(unreadable.handle)
        val refused = thrownBy { fixture.reopen().personaKey(unreadable.handle) }
        val headRefused = thrownBy { held.lastSigned() }
        val listedWhileUnreadable = fixture.reopen().personaKeyHandles().toSet()
        val otherBack = fixture.reopen().personaKey(other.handle)?.id
        fixture.reopen().forgetPersonaKey(unreadable.handle)
        val afterForget = fixture.reopen()
        val forgottenRead = thrownBy { assertNull(afterForget.personaKey(unreadable.handle)) }
        val listedAfterForget = afterForget.personaKeyHandles().toSet()

        assertAll(
            { assertEquals(unreadable.id, held.id, "precondition: the key read back as itself") },
            { assertNotNull(headBefore, "precondition: it had a head to read") },
            { assertIs<IllegalStateException>(refused, "a record the store cannot read is refused with IllegalStateException: $refused") },
            { assertIs<IllegalStateException>(headRefused, "and so is a held key's head: $headRefused") },
            { assertEquals(setOf(unreadable.handle, other.handle), listedWhileUnreadable, "it is still listed") },
            { assertEquals(other.id, otherBack, "the other key is untouched") },
            { assertNull(forgottenRead, "forgetting removes it: the handle then names nothing") },
            { assertEquals(setOf(other.handle), listedAfterForget, "and it is no longer listed") },
        )
    }

    // ── The store as a whole ─────────────────────────────────────────────────

    /**
     * A lock the store cannot take is the whole store's failure, never one bad record: whatever needs
     * the lock throws [PersonaKeyStoreUnavailableException] and changes nothing. A call that takes no
     * lock on this store may succeed. No call throws [IllegalStateException], which would hide the
     * persona, and none answers `null`, which would say there is no key.
     *
     * Checks nothing on a store whose [PersonaKeyStoreFixture.breakLock] answers `null`.
     */
    @Test
    public fun aLockThatCannotBeTakenIsTheStoresFailureNotTheRecords(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val made = fixture.newStore().newPersonaKey()
        val head = made.signNext(composer(), ::wireOf)
        val store = fixture.reopen()
        val held = assertNotNull(store.personaKey(made.handle), "precondition: before the rig the record read back")
        val composed = mutableListOf<Composed>()

        val repair = fixture.breakLock(made.handle) ?: return@runTest
        var read: DeviceKey? = null
        val readFailure = thrownBy { read = store.personaKey(made.handle) }
        val signFailure = thrownBy { held.signNext(composer(composed), ::wireOf) }
        val listFailure = thrownBy { store.personaKeyHandles() }
        repair.repair()

        val after = fixture.reopen()
        val back = after.personaKey(made.handle)
        val headBack = back?.lastSigned()
        // Last, on a rig of its own: a store whose forget takes no lock erases the key here.
        val again = assertNotNull(fixture.breakLock(made.handle), "precondition: the lock breaks twice")
        val forgetFailure = thrownBy { after.forgetPersonaKey(made.handle) }
        again.repair()
        val afterForget = fixture.reopen().personaKey(made.handle)?.id

        assertAll(
            { assertStoreFailureOr(readFailure, "personaKey") { read?.id == made.id } },
            { assertIs<PersonaKeyStoreUnavailableException>(signFailure, "signNext: $signFailure") },
            { assertEquals(0, composed.size, "and nothing was composed without the lock") },
            { assertStoreFailureOr(listFailure, "personaKeyHandles") { true } },
            { assertEquals(made.id, back?.id, "once the lock can be taken the key is as it was") },
            { assertContentEquals(wireOf(head), headBack, "with its head") },
            { assertStoreFailureOr(forgetFailure, "forgetPersonaKey") { true } },
            { assertEquals(if (forgetFailure == null) null else made.id, afterForget, "a forget that threw erased nothing") },
        )
    }

    /**
     * A store that cannot list its keys says so with [PersonaKeyStoreUnavailableException]: never an
     * empty list, and never [IllegalStateException]. While its keys are out of reach, a read answers the
     * key or throws the same type; it does not throw [IllegalStateException], which would hide every
     * persona one by one, or answer `null`. Once they are in reach again, everything is as it was.
     *
     * Checks nothing on a store whose [PersonaKeyStoreFixture.breakListing] answers `null`.
     */
    @Test
    public fun keysThatCannotBeListedAreTheStoresFailureNotTheRecords(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val made = fixture.newStore().newPersonaKey()
        val head = made.signNext(composer(), ::wireOf)
        val store = fixture.reopen()
        val held = assertNotNull(store.personaKey(made.handle), "precondition: before the rig the record read back")
        val listedBefore = store.personaKeyHandles()

        val repair = fixture.breakListing() ?: return@runTest
        val listFailure = thrownBy { store.personaKeyHandles() }
        var read: DeviceKey? = null
        val readFailure = thrownBy { read = store.personaKey(made.handle) }
        var headRead: ByteArray? = null
        val headFailure = thrownBy { headRead = held.lastSigned() }
        repair.repair()

        val after = fixture.reopen()
        val listedAfter = after.personaKeyHandles()
        val back = after.personaKey(made.handle)
        val headBack = back?.lastSigned()

        assertAll(
            { assertEquals(listOf(made.handle), listedBefore, "precondition: before the rig the store listed the key") },
            { assertIs<PersonaKeyStoreUnavailableException>(listFailure, "personaKeyHandles: $listFailure") },
            { assertStoreFailureOr(readFailure, "personaKey") { read?.id == made.id } },
            { assertStoreFailureOr(headFailure, "lastSigned") { headRead.contentEquals(wireOf(head)) } },
            { assertEquals(listedBefore, listedAfter, "once the keys can be listed they are") },
            { assertEquals(made.id, back?.id, "and the key is as it was") },
            { assertContentEquals(wireOf(head), headBack, "with its head") },
        )
    }

    /**
     * When what holds the keys refuses every one of them, no key is to blame: each read answers its key or
     * throws [PersonaKeyStoreUnavailableException]. It does not throw [IllegalStateException], which would
     * hide every persona, or answer `null`. Once the keys are answered for again, each is as it was.
     *
     * Checks nothing on a store whose [PersonaKeyStoreFixture.refuseEveryKey] answers `null`.
     */
    @Test
    public fun aStoreThatRefusesEveryKeyBlamesNone(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val first = fixture.newStore()
        val made = List(2) { first.newPersonaKey() }
        val readBefore = fixture.reopen().let { store -> made.map { store.personaKey(it.handle)?.id } }

        val repair = fixture.refuseEveryKey() ?: return@runTest
        val refused = fixture.reopen()
        val during = made.map { key ->
            var read: DeviceKey? = null
            val failure = thrownBy { read = refused.personaKey(key.handle) }
            Triple(key, failure, read)
        }
        repair.repair()
        val readAfter = fixture.reopen().let { store -> made.map { store.personaKey(it.handle)?.id } }

        assertAll(
            { assertEquals(made.map { it.id }, readBefore, "precondition: before the rig both keys read back") },
            *during.map { (key, failure, read) -> { assertStoreFailureOr(failure, "personaKey") { read?.id == key.id } } }.toTypedArray(),
            { assertEquals(made.map { it.id }, readAfter, "once the store answers again both keys are as they were") },
        )
    }

    /**
     * A store whose keys go out of reach between the read of a head and its write says so with
     * [PersonaKeyStoreUnavailableException] from [PersonaDeviceKey.signNext], and has kept nothing: once
     * they are in reach the head is the old one, and the next statement takes the seq the failed one had.
     * A store that can still write answers the statement it kept.
     *
     * Checks nothing on a store whose [PersonaKeyStoreFixture.breakListing] answers `null`.
     */
    @Test
    public fun aStoreThatGoesOutOfReachWhileAKeySignsKeepsNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val made = fixture.newStore().newPersonaKey()
        val first = made.signNext(composer(), ::wireOf)
        val held = assertNotNull(fixture.reopen().personaKey(made.handle), "precondition: before the rig the record read back")
        val composed = mutableListOf<Composed>()
        var repair: PersonaKeyStoreRepair? = null

        var signed: SignedNext? = null
        val failure = thrownBy {
            signed = held.signNext({ seq, prev -> composer(composed)(seq, prev).also { repair = fixture.breakListing() } }, ::wireOf)
        }
        val rigged = repair ?: return@runTest
        rigged.repair()
        val back = assertNotNull(fixture.reopen().personaKey(made.handle), "once the keys are in reach the key is there")
        val headBack = back.lastSigned()
        val kept = signed
        back.signNext(composer(composed), ::wireOf)

        assertAll(
            { assertEquals(2, composed.size, "precondition: the failed call composed, so the rig fell between its read and its write") },
            { assertStoreFailureOr(failure, "signNext") { kept != null } },
            { assertContentEquals(wireOf(kept ?: first), headBack, "the head is the last statement a caller was given") },
            { assertEquals(if (kept == null) 2L else 3L, composed.last().seq, "and the next statement follows it") },
        )
    }

    /**
     * A key whose record cannot be erased is that key's failure, and no other's: a forget throws
     * [IllegalStateException], as an unreadable record does, never a platform's own type and never
     * [PersonaKeyStoreUnavailableException], which would fail every persona's open for one key. The other
     * keys still read. Once it can be erased, the key is as it was, and a forget erases it.
     *
     * Checks nothing on a store whose [PersonaKeyStoreFixture.breakErase] answers `null`.
     */
    @Test
    public fun aKeyThatCannotBeErasedIsThatKeysFailure(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val stuck = store.newPersonaKey()
        val other = store.newPersonaKey()

        val repair = fixture.breakErase(stuck.handle) ?: return@runTest
        val failure = thrownBy { store.forgetPersonaKey(stuck.handle) }
        val wipeFailure = thrownBy { fixture.reopen().forget() }
        val listedDuring = fixture.reopen().personaKeyHandles()
        repair.repair()
        val back = fixture.reopen().personaKey(stuck.handle)?.id
        fixture.reopen().forgetPersonaKey(stuck.handle)
        val gone = fixture.reopen().personaKey(stuck.handle)

        assertAll(
            { assertIs<IllegalStateException>(failure, "forgetPersonaKey: $failure") },
            { assertIs<IllegalStateException>(wipeFailure, "forget: $wipeFailure") },
            { assertTrue(stuck.handle in listedDuring, "the key is still listed") },
            { assertEquals(stuck.id, back, "a forget that threw erased nothing") },
            { assertNull(gone, "and one that can erase it does") },
            { assertNotEquals(stuck.id, other.id, "precondition: two keys") },
        )
    }

    /**
     * A persona whose forget cannot finish, because its key cannot be erased, keeps no other persona from
     * opening, and its forget is finished by the first [PersonaStore.open] that can.
     *
     * Checks nothing on a store whose [PersonaKeyStoreFixture.breakErase] answers `null`.
     */
    @Test
    public fun aPersonaWhoseKeyCannotBeErasedKeepsNoOtherFromOpening(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val durable = InMemoryDurableStore()
        val store = PersonaStore.open(durable, fixture.newStore())
        val stuck = store.mint(Random(1))
        val other = store.mint(Random(2))

        val repair = fixture.breakErase(stuck.key.handle) ?: return@runTest
        val forgetFailure = thrownBy { store.forget(stuck.id) }
        var during: List<PersonaId>? = null
        val openFailure = thrownBy { during = PersonaStore.open(durable, fixture.reopen()).personas().map { it.id } }
        repair.repair()
        val after = PersonaStore.open(durable, fixture.reopen()).personas().map { it.id }
        val listed = fixture.reopen().personaKeyHandles()

        assertAll(
            { assertNotNull(forgetFailure, "precondition: the forget could not finish") },
            { assertNull(openFailure, "the store opens: $openFailure") },
            { assertEquals(listOf(other.id), during, "with the other persona") },
            { assertEquals(listOf(other.id), after, "as it does once the key can be erased") },
            { assertEquals(listOf(other.key.handle), listed, "which that open finishes") },
        )
    }

    /**
     * A store that can read every record and change none, such as a key directory that has lost its write
     * permission, keeps no persona from opening but the one being forgotten. The forget cannot start, which
     * is that key's failure: [IllegalStateException], with the key as it was. The first [PersonaStore.open]
     * that can change the records finishes it.
     *
     * Checks nothing on a store whose [PersonaKeyStoreFixture.refuseChanges] answers `null`.
     */
    @Test
    public fun aForgetThatCannotStartKeepsNoOtherPersonaFromOpening(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val durable = InMemoryDurableStore()
        val keys = fixture.newStore()
        // Its lock is there from now on, so the device forget below reaches the persona keys.
        keys.deviceKey()
        val store = PersonaStore.open(durable, keys)
        val stuck = store.mint(Random(1))
        val other = store.mint(Random(2))

        val repair = fixture.refuseChanges() ?: return@runTest
        val forgetFailure = thrownBy { store.forget(stuck.id) }
        val keyFailure = thrownBy { fixture.reopen().forgetPersonaKey(stuck.key.handle) }
        val wipeFailure = thrownBy { fixture.reopen().forget() }
        val makeFailure = thrownBy { fixture.reopen().newPersonaKey() }
        var during: List<PersonaId>? = null
        val openFailure = thrownBy { during = PersonaStore.open(durable, fixture.reopen()).personas().map { it.id } }
        repair.repair()
        val back = fixture.reopen().personaKey(stuck.key.handle)?.id
        val after = PersonaStore.open(durable, fixture.reopen()).personas().map { it.id }
        val listed = fixture.reopen().personaKeyHandles()

        assertAll(
            { assertNotNull(forgetFailure, "precondition: the forget could not start") },
            { assertIs<IllegalStateException>(keyFailure, "forgetPersonaKey: $keyFailure") },
            { assertIs<IllegalStateException>(wipeFailure, "forget: $wipeFailure") },
            {
                assertTrue(
                    makeFailure is IllegalStateException || makeFailure is PersonaKeyStoreUnavailableException,
                    "newPersonaKey: $makeFailure",
                )
            },
            { assertNull(openFailure, "the store opens: $openFailure") },
            { assertEquals(listOf(other.id), during, "with the other persona") },
            { assertEquals(stuck.key.id, back, "the forgets that threw erased nothing") },
            { assertEquals(listOf(other.id), after, "and the other persona still opens once they can") },
            { assertEquals(listOf(other.key.handle), listed, "when that open finishes the forget") },
        )
    }

    /**
     * A forget of the whole device that cannot start throws a documented failure, whether or not the device
     * ever made a key: [IllegalStateException] where the store reads and changes nothing, and that or
     * [PersonaKeyStoreUnavailableException] where its keys cannot be reached. Never a platform's own type. A
     * store that never kept anything may return instead, with nothing to erase. Forgetting again once the
     * store is well erases the device key and its grants.
     *
     * Checks only what [PersonaKeyStoreFixture.refuseChanges] and [PersonaKeyStoreFixture.breakListing] can
     * rig: nothing on a store where both answer `null`.
     */
    @Test
    public fun aDeviceForgetThatCannotStartThrowsADocumentedFailure(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rigs = listOf<Pair<String, suspend PersonaKeyStoreFixture.() -> PersonaKeyStoreRepair?>>(
            "no change taken" to { refuseChanges() },
            "keys out of reach" to { breakListing() },
        )
        val checks = rigs.flatMap { (rigName, rig) ->
            listOf(false, true).flatMap { hadKey -> deviceForgetChecks("$rigName, ${if (hadKey) "a device key" else "nothing"} made", hadKey, rig) }
        }

        assertAll(*checks.toTypedArray())
    }

    /** One arm of [aDeviceForgetThatCannotStartThrowsADocumentedFailure]; no checks where [rig] answers `null`. */
    private suspend fun deviceForgetChecks(
        arm: String,
        hadKey: Boolean,
        rig: suspend PersonaKeyStoreFixture.() -> PersonaKeyStoreRepair?,
    ): List<() -> Unit> {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val made = if (hadKey) store.deviceKey().id else null
        if (made != null) store.keepGrant(Grant.issue(DeviceKey.generate(), made, GrantScope.Room("A"), T, T + HOUR))
        // Read only where there is a grant: reading takes the store's lock, and a store never used has none yet.
        val held = if (hadKey) store.grants().size else 0

        val repair = fixture.rig() ?: return emptyList()
        val failure = thrownBy { store.forget() }
        repair.repair()
        val again = thrownBy { fixture.reopen().forget() }
        val left = fixture.reopen().grants()
        val next = fixture.reopen().deviceKey().id

        return listOf(
            { assertEquals(if (hadKey) 1 else 0, held, "$arm: precondition: the grants held") },
            {
                val documented = failure is IllegalStateException || failure is PersonaKeyStoreUnavailableException ||
                    (failure == null && !hadKey)
                assertTrue(documented, "$arm: forget threw $failure")
            },
            { assertNull(again, "$arm: forgetting again does not throw") },
            { assertEquals(emptyList(), left, "$arm: and erases the grants") },
            { assertNotEquals(made, next, "$arm: and the device key") },
        )
    }

    /** [call] threw the store's failure, or threw nothing and [answered] what it should have. */
    private fun assertStoreFailureOr(failure: Throwable?, call: String, answered: () -> Boolean) {
        if (failure == null) {
            assertTrue(answered(), "$call answered, and not with what the store holds")
        } else {
            assertIs<PersonaKeyStoreUnavailableException>(failure, "$call: $failure")
        }
    }

    // ── The chain ────────────────────────────────────────────────────────────

    /** Each statement takes the next seq and names the hash of the layout before it, across a restart. */
    @Test
    public fun signNextTakesConsecutiveSeqAndChainsPrev(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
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

    /**
     * A restore from backup rewinds the key and its head together, and the chain resumes from there.
     * The whole store goes back: a key minted after the backup is gone, and one forgotten after it is
     * back with the head it had.
     */
    @Test
    public fun headAndKeyRestoreTogether(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val key = store.newPersonaKey()
        val calls = mutableListOf<Composed>()
        val atBackup = key.signNext(composer(calls), ::wireOf)
        val forgottenLater = store.newPersonaKey()
        val forgottenHead = forgottenLater.signNext(composer(), ::wireOf)
        val backup = fixture.snapshot()
        key.signNext(composer(calls), ::wireOf)
        val moved = key.signNext(composer(calls), ::wireOf)
        val headBeforeRestore = key.lastSigned()
        val mintedLater = store.newPersonaKey()
        store.forgetPersonaKey(forgottenLater.handle)
        val forgottenBeforeRestore = store.personaKey(forgottenLater.handle)

        backup.restore()
        val restored = fixture.reopen()
        val back = assertNotNull(restored.personaKey(key.handle), "the restored backup holds the key")
        val restoredHead = back.lastSigned()
        back.signNext(composer(calls), ::wireOf)
        val mintedAfterRestore = restored.personaKey(mintedLater.handle)
        val forgottenBack = assertNotNull(restored.personaKey(forgottenLater.handle), "a key forgotten after the backup comes back with it")
        val forgottenBackHead = forgottenBack.lastSigned()
        val listed = restored.personaKeyHandles().toSet()

        assertAll(
            { assertContentEquals(wireOf(moved), headBeforeRestore, "precondition: the head moved past the backup") },
            { assertEquals(key.id, back.id, "the key comes back with the backup") },
            { assertContentEquals(wireOf(atBackup), restoredHead, "and its head is the backup's") },
            { assertEquals(2L, calls.last().seq, "the next statement takes the backup's seq + 1") },
            { assertEquals(hashOf(atBackup.layout), calls.last().prev, "and names the backup's head") },
            { assertNull(forgottenBeforeRestore, "precondition: the other key was forgotten after the backup") },
            { assertNull(mintedAfterRestore, "a key minted after the backup is gone after the restore") },
            { assertEquals(forgottenLater.id, forgottenBack.id, "the forgotten key is the same key") },
            { assertContentEquals(wireOf(forgottenHead), forgottenBackHead, "with its head from the backup") },
            { assertEquals(setOf(key.handle, forgottenLater.handle), listed, "the restored store lists exactly the backup's handles") },
        )
    }

    /** A head that cannot be written returns no statement, and leaves the head where it was. */
    @Test
    public fun failedHeadWriteReturnsNoStatement(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val key = fixture.newStore().newPersonaKey()
        val calls = mutableListOf<Composed>()
        val kept = key.signNext(composer(calls), ::wireOf)

        fixture.failNextWrite()
        val failure = thrownBy { key.signNext(composer(calls), ::wireOf) }
        val composedThroughFailure = calls.map { it.seq }
        val headAfter = key.lastSigned()
        val headAfterRestart = assertNotNull(fixture.reopen().personaKey(key.handle)).lastSigned()
        key.signNext(composer(calls), ::wireOf)

        assertAll(
            { assertIs<IllegalStateException>(failure, "the failed write throws out of signNext") },
            { assertEquals(listOf(1L, 2L), composedThroughFailure, "precondition: the failed call composed seq 2 before its write failed") },
            { assertEquals(listOf(1L, 2L, 2L), calls.map { it.seq }, "and the next call composed seq 2 again") },
            { assertContentEquals(wireOf(kept), headAfter, "the head is unchanged") },
            { assertContentEquals(wireOf(kept), headAfterRestart, "and so after a restart") },
            { assertEquals(2L, calls.last().seq, "the next statement takes the seq the failed one did not keep") },
            { assertEquals(hashOf(kept.layout), calls.last().prev, "and names the last kept statement") },
        )
    }

    /**
     * A new key whose record cannot be written is not kept: [PersonaKeyStore.newPersonaKey] throws
     * [IllegalStateException], never a platform's own type, and the next one is made.
     */
    @Test
    public fun aNewKeyThatCannotBeWrittenIsNotKept(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val before = store.newPersonaKey()

        fixture.failNextWrite()
        val failure = thrownBy { store.newPersonaKey() }
        val listed = fixture.reopen().personaKeyHandles()
        val next = store.newPersonaKey()
        val listedNext = fixture.reopen().personaKeyHandles().toSet()

        assertAll(
            { assertIs<IllegalStateException>(failure, "newPersonaKey: $failure") },
            { assertEquals(listOf(before.handle), listed, "no key is kept") },
            { assertEquals(setOf(before.handle, next.handle), listedNext, "the next one is") },
        )
    }

    /** Callers racing on one key in one process each get their own seq, in a single chain. */
    @Test
    public fun concurrentSignNextInOneProcessNeverSharesASeq(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val made = store.newPersonaKey()
        val reopened = fixture.reopen()
        // Three views of one key, one through a second store over the same medium: the lock is the
        // key's in this process, not one object's or one store instance's.
        val views = listOf(made, assertNotNull(store.personaKey(made.handle)), assertNotNull(reopened.personaKey(made.handle)))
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
        val highest = results.firstOrNull { it.layout.contentEquals(bySeq.last().layout) }?.let(::wireOf)

        assertAll(
            { assertNotSame(store, reopened, "precondition: the third view is through a new store") },
            { assertEquals(0, overlaps, "no two composes ran at once") },
            { assertEquals((1L..CALLERS).toList(), bySeq.map { it.seq }, "every seq from 1 to $CALLERS once") },
            { assertTrue(bySeq.zipWithNext().all { (a, b) -> b.prev == hashOf(a.layout) }, "one chain, each naming the one before") },
            { assertEquals(CALLERS, results.map { it.layout.toList() }.toSet().size, "every caller got its own statement") },
            { assertContentEquals(highest, head, "the head is the highest seq's") },
        )
    }

    // ── Beside the device key ────────────────────────────────────────────────

    /**
     * Making, signing with and forgetting persona keys leaves the device's own key and its grants as
     * they were, and no persona key is the device key.
     *
     * The device key is read back through a **new** store over the medium, since a store that caches
     * its key would show no damage through the instance that made it.
     */
    @Test
    public fun deviceKeyIsUntouchedByPersonaKeys(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val device = store.deviceKey()
        val grant = Grant.issue(DeviceKey.generate(), device.id, GrantScope.Room("A"), T, T + HOUR)
        store.keepGrant(grant)
        val keys = List(KEYS) { store.newPersonaKey() }
        keys.forEach { it.signNext(composer(), ::wireOf) }
        store.forgetPersonaKey(keys.first().handle)
        val devicesAfter = fixture.reopen()
        val after = devicesAfter.deviceKey()
        val grantsAfter = devicesAfter.grants()
        val stillSigns = device.id.verify(MESSAGE, after.sign(MESSAGE))

        assertAll(
            { assertNotSame(store, devicesAfter, "precondition: the device key is read back through a new store") },
            { assertEquals(device.id, after.id, "the device key is the same key") },
            { assertEquals(listOf(grant), grantsAfter, "its grant is still held") },
            { assertTrue(keys.none { it.id == device.id }, "no persona key is the device key") },
            { assertTrue(keys.none { it.sealingKey.compressedPoint().contentEquals(device.id.compressedPoint()) }, "nor its sealing key") },
            { assertTrue(stillSigns, "the device key still signs for its name") },
        )
    }

    /**
     * [DeviceKeyStore.forget] erases every persona key and head with the device key and the grants:
     * none listed, none readable, none back after a restart, and a key handed out before signs nothing
     * more. One of the keys is a damaged record, which the forget must erase without reading.
     *
     * The precondition is asserted, not assumed: every key was listed before the forget, and the damaged
     * one was refused, so "nothing named after" cannot come from a store that never kept them or a rig
     * that damaged nothing.
     */
    @Test
    public fun forgetErasesEveryPersonaKeyAndHead(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val keys = List(KEYS) { store.newPersonaKey() }
        keys.forEach { it.signNext(composer(), ::wireOf) }
        val damaged = store.newPersonaKey()
        damaged.signNext(composer(), ::wireOf)
        fixture.damageKey(damaged.handle)
        val all = keys + damaged
        val listedBefore = fixture.reopen().personaKeyHandles().toSet()
        val refusedBefore = thrownBy { fixture.reopen().personaKey(damaged.handle) }

        store.forget()
        val reopened = fixture.reopen()
        val listedAfter = store.personaKeyHandles()
        val listedAfterRestart = reopened.personaKeyHandles()
        val readsAfter = all.map { key -> thrownBy { assertNull(reopened.personaKey(key.handle)) } }
        val headsAfter = keys.map { it.lastSigned() }
        val signsAfter = keys.map { thrownBy { it.signNext(composer(), ::wireOf) } }

        assertAll(
            { assertEquals(all.map { it.handle }.toSet(), listedBefore, "precondition: every key was listed, the damaged one too") },
            { assertIs<IllegalStateException>(refusedBefore, "precondition: the damaged record was refused") },
            { assertEquals(emptyList(), listedAfter, "no handle is listed") },
            { assertEquals(emptyList(), listedAfterRestart, "nor after a restart") },
            { assertEquals(all.map { null }, readsAfter, "no handle names a key, the damaged one included: $readsAfter") },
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
        val key = newPersonaFixture().newStore().newPersonaKey()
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
    internal class Composed(val seq: Long, val prev: StatementHash?, val layout: ByteArray)

    /** A `compose` that records each call in [calls]. */
    internal fun composer(calls: MutableList<Composed> = mutableListOf()): suspend (Long, StatementHash?) -> ByteArray =
        { seq, prev -> layoutAt(seq, prev).also { calls += Composed(seq, prev, it) } }

    /**
     * A persona-tagged layout carrying [seq] and [prev]: `u16 tag length ‖ tag ‖ version ‖ (u16 length
     * ‖ field)…`, the header every persona statement opens with. Its tag is one no real statement
     * uses, so nothing here can be mistaken for one.
     */
    internal fun layoutAt(seq: Long, prev: StatementHash?, tag: String = SUITE_TAG): ByteArray {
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
    internal fun wireOf(layout: ByteArray, signature: StatementSignature): ByteArray =
        layout + signature.signer.compressedPoint() + signature.value

    private fun wireOf(signed: SignedNext): ByteArray = wireOf(signed.layout, signed.signature)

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
        const val T = 1_700_000_000_000L
        const val HOUR = 3_600_000L
    }
}

/**
 * How a [PersonaKeyStoreConformanceSuite] reaches the store under test and its medium.
 *
 * Every hook is required. A store with no medium to fail or back up has no business in this suite:
 * the head's whole point is to survive a restart, a failed write and a restore. So a store whose device
 * key keeps nothing across a restart, such as [InMemoryDeviceKeyStore][us.tractat.kuilt.identity.InMemoryDeviceKeyStore],
 * still gives its persona fixture a medium that a reopen shares, as a directory would.
 */
public interface PersonaKeyStoreFixture {
    /** The first store over this fixture's fresh medium. */
    public suspend fun newStore(): DeviceKeyStore

    /**
     * A **new** store over the same medium, as after the app restarts: the same persona keys, the same
     * device key and the same grants. Never the store returned before.
     */
    public suspend fun reopen(): DeviceKeyStore

    /** A backup of the whole medium as it is now, which [PersonaKeyStoreBackup.restore] puts back. */
    public suspend fun snapshot(): PersonaKeyStoreBackup

    /**
     * Makes the medium's next write fail, as a full disk or a refused Keychain update would: the
     * write throws and leaves the medium as it was. Only the next write; the one after succeeds.
     */
    public fun failNextWrite()

    /**
     * Damages the record kept under [handle] so that its read-back fails, as a truncated file, a
     * corrupted Keychain item or a private half that no longer signs for its name would. The store
     * must then refuse it from [PersonaKeyStore.personaKey] on a [reopen]ed store.
     *
     * Non-nullable on purpose: a store that cannot reach a damaged record would pass the damage
     * property by never being in the state it checks, and so would every store written after it.
     */
    public suspend fun damageKey(handle: PersonaKeyHandle)

    /**
     * Makes the record kept under [handle] one the store cannot read, though it is still there: a file
     * with the wrong owner or mode, a Keychain that will not answer for the item. Every read of it
     * from then on fails, on every store over the medium, until it is forgotten; a forget still
     * removes it. The store must then throw [IllegalStateException] from [PersonaKeyStore.personaKey]
     * and from [PersonaDeviceKey.lastSigned].
     *
     * The hook checks that its rig took: a `chmod 000` that a superuser reads straight through throws
     * from here rather than leaving a readable record, which would pass the property by never being
     * in the state it checks.
     *
     * Non-nullable on purpose, as [damageKey] is. A medium whose real reads cannot be made to fail one
     * record says so on its override and fails the read in a wrapper in front of the medium, as
     * [failNextWrite] does for a write.
     */
    public suspend fun makeUnreadable(handle: PersonaKeyHandle)

    /**
     * Makes the lock [PersonaDeviceKey.signNext] takes on [handle] impossible to take, on every store
     * over the medium, until the answer is repaired: a lock file the process may not open. Every store
     * must then throw [PersonaKeyStoreUnavailableException] from whatever needs it.
     *
     * Answers `null` only where taking the lock cannot fail, such as a mutex in this process, and the
     * override says why. The property then checks nothing.
     */
    public suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair?

    /**
     * Makes the place the store keeps its keys impossible to list, on every open store over the medium,
     * until the answer is repaired: a key directory out of reach, a Keychain that will not list. The keys
     * themselves stay as they are.
     *
     * Answers `null` only where a listing cannot fail, such as a map in memory, and the override says why.
     * The property then checks nothing.
     */
    public suspend fun breakListing(): PersonaKeyStoreRepair?

    /**
     * Makes whatever holds the keys refuse to read every one of them, on every store over the medium, until
     * the answer is repaired: a Keychain not yet unlocked, an Android Keystore that has stopped, a database
     * that will not open. No key is damaged. This is the store's failure, where [makeUnreadable] is one
     * key's.
     *
     * Answers `null` only where one thing does not answer for every key, such as a map in memory or a file
     * for each, and the override says why. The property then checks nothing.
     */
    public suspend fun refuseEveryKey(): PersonaKeyStoreRepair?

    /**
     * Makes the record kept under [handle] impossible to erase, on every store over the medium, until the
     * answer is repaired: a key file the file system will not delete, a Keychain that refuses to delete the
     * item. The record is still there and still listed, though it may not read meanwhile; every other record
     * can be erased. The store must then throw [IllegalStateException] from
     * [PersonaKeyStore.forgetPersonaKey] and [DeviceKeyStore.forget].
     *
     * Answers `null` only where an erase cannot fail, such as from a map in memory, and the override says
     * why. The properties then check nothing.
     */
    public suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair?

    /**
     * Makes the place the store keeps its keys take no new record and give none up, on every store over the
     * medium, until the answer is repaired: a key directory that has lost its write permission. Every record
     * still reads, and a lock taken before can still be taken. The store must then throw
     * [IllegalStateException] from [PersonaKeyStore.forgetPersonaKey] and [DeviceKeyStore.forget].
     *
     * The hook checks that its rig took, as [makeUnreadable] does: a superuser writes to such a directory.
     *
     * Answers `null` only where nothing refuses changes and still answers reads, such as a map in memory, and
     * the override says why. The property then checks nothing.
     */
    public suspend fun refuseChanges(): PersonaKeyStoreRepair?
}

/** Undoes a rig of one of [PersonaKeyStoreFixture]'s hooks that break the store until they are repaired. */
public fun interface PersonaKeyStoreRepair {
    /** Puts back what the rig took away. */
    public suspend fun repair()
}

/** A backup taken by [PersonaKeyStoreFixture.snapshot]. */
public fun interface PersonaKeyStoreBackup {
    /** Puts the medium back as it was when the backup was taken. Open stores see it after a reopen. */
    public suspend fun restore()
}
