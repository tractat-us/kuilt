@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class) // runCurrent

package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A [PersonaStore.mint] that fails after its key signed the inception leaves that persona
 * unfinished, and the next mint in the same process finishes it instead of making a second persona
 * (#4064). Every test counts the key store's handles: the defect is a second key, and a second
 * persona at the next open.
 */
class PersonaStoreMintRetryTest {
    private val scheme = FakeKeyScheme(Random(4064))
    private val medium = InMemoryDeviceKeyStore.Medium()
    private val keys: DeviceKeyStore = InMemoryDeviceKeyStore.over(medium, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
    private val durable = FailingWrites()

    private suspend fun open(keys: DeviceKeyStore = this.keys): PersonaStore = PersonaStore.open(durable, keys, scheme)

    private suspend fun handles(): List<PersonaKeyHandle> = keys.personaKeyHandles()

    private suspend fun reopened(): List<PersonaId> = open().personas().map { it.id }

    /** The persona the key under [handle] incepted, read from its head. */
    private suspend fun incepted(handle: PersonaKeyHandle): PersonaId {
        val key = keys.personaKey(handle) ?: fail("no key under $handle")
        val head = key.lastSigned()?.let { PersonaStatement.decode(it) }
        return assertIs<Inception>(head, "the key holds an inception").persona
    }

    private suspend fun recoveryKey(): DidKey = scheme.generate().id

    /** The handles of the mint plans the durable bytes keep, read from the bytes themselves. */
    private suspend fun keptPlans(): List<PersonaKeyHandle> {
        val bytes = durable.read(PersonaStore.DEFAULT_STORE_KEY) ?: return emptyList()
        return (PersonaStoreLayout.decode(bytes) ?: fail("the store's bytes do not decode")).pending.map { it.handle }
    }

    /** Whether the durable bytes hold [key]'s point anywhere: a recovery `did:key` kept on disk. */
    private suspend fun bytesName(key: DidKey): Boolean {
        val bytes = durable.read(PersonaStore.DEFAULT_STORE_KEY) ?: return false
        return key.compressedPoint().toHexString() in bytes.toHexString()
    }

    /**
     * A mint with [method] as its one recovery method, cut short after its plan's write and before its
     * key signed: the key's handle, and the store the mint threw on, which still holds the plan.
     */
    private suspend fun planOnAnUnsignedKey(method: RecordedRecovery): Pair<PersonaKeyHandle, PersonaStore> {
        val failing = FailingSign(keys, medium)
        failing.before = true
        val before = handles().toSet()
        val store = open(failing)
        assertFailsWith<IllegalStateException> { store.mint(Random(1), listOf(RecoveryKeySource { method })) }
        val made = handles().single { it !in before }
        assertNull(keys.personaKey(made)?.lastSigned(), "the rig: the key never signed")
        assertEquals(listOf(made), keptPlans().filter { it == made }, "the rig: its plan is kept")
        return made to store
    }

    /** Has the key under [handle] sign an endorsement about [persona], straight through the key store. */
    private suspend fun signEndorsementWith(handle: PersonaKeyHandle, persona: PersonaId) {
        val key = keys.personaKey(handle) ?: fail("no key under $handle")
        val sealing = PersonaSealingKey(scheme.generate().id.compressedPoint())
        val endorsed = recoveryKey()
        key.signNext(
            compose = { seq, prev -> Endorsement.layout(persona, CausalFields.Device(Dot(key.id.replica, seq), prev, emptyList()), endorsed, sealing, DeviceRank.Trusted) },
            wire = { l, s -> PersonaStatementCodec.wire(l, listOf(s)) },
        )
    }

    private fun source(key: DidKey) = RecoveryKeySource { RecordedRecovery.P256(key) }

    /** The positive control: the mutant that never records an unfinished mint turns this red. */
    @Test
    fun aRetryAfterAFailedWriteFinishesTheFirstPersona() = runTest {
        val store = open()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val first = incepted(failed)
        val pendingAfterFailure = store.pending()
        val retried = store.mint(Random(2))
        val handlesAfterRetry = handles()
        val pendingAfterRetry = store.pending()
        val reopened = reopened()
        assertAll(
            { assertEquals(1, durable.failures, "the rig: the mapping write failed") },
            { assertEquals(listOf(failed), pendingAfterFailure, "the key is pending until the retry") },
            { assertEquals(first, retried.id, "the retry finishes the first persona") },
            { assertEquals(failed, retried.key.handle, "on the first key") },
            { assertEquals(1, retried.generation) },
            { assertEquals(listOf(failed), handlesAfterRetry, "no second key") },
            { assertEquals(emptyList(), pendingAfterRetry) },
            { assertEquals(listOf(first), store.personas().map { it.id }) },
            { assertEquals(listOf(first), reopened, "and one persona at the next open") },
        )
    }

    @Test
    fun aThrowAfterTheKeyCommittedIsFinishedByTheRetry() = runTest {
        val failing = FailingSign(keys, medium)
        val store = open(failing)
        failing.after = true
        val failure = assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val first = incepted(failed)
        val retried = store.mint(Random(2))
        val handlesAfterRetry = handles()
        val reopened = reopened()
        assertAll(
            { assertEquals(FailingSign.AFTER, failure.message, "the rig: the throw came after the commit") },
            { assertEquals(first, retried.id) },
            { assertEquals(failed, retried.key.handle) },
            { assertEquals(listOf(failed), handlesAfterRetry, "no second key") },
            { assertEquals(listOf(first), reopened) },
        )
    }

    @Test
    fun aThrowBeforeTheKeyCommittedIsRetriedOnTheSameKey() = runTest {
        val failing = FailingSign(keys, medium)
        val store = open(failing)
        failing.before = true
        val failure = assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val headAfterFailure = keys.personaKey(failed)?.lastSigned()
        val retried = store.mint(Random(2))
        val handlesAfterRetry = handles()
        val incepted = incepted(failed)
        val reopened = reopened()
        assertAll(
            { assertTrue("medium refused" in failure.message.orEmpty(), "the rig: the key's write failed: ${failure.message}") },
            { assertNull(headAfterFailure, "the rig: the key never signed") },
            { assertEquals(failed, retried.key.handle, "the retry incepts on the key the first call made") },
            { assertEquals(incepted, retried.id) },
            { assertEquals(listOf(failed), handlesAfterRetry, "no second key") },
            { assertEquals(listOf(retried.id), reopened) },
        )
    }

    /**
     * A mint with recovery methods keeps its plan before its key signs, so its retry finishes it with
     * the methods the first call's sources gave, and asks no source: the retry's own sources are not
     * asked at all, even ones that would give other methods. A passkey source asked again would make a
     * second passkey (#3958).
     */
    @Test
    fun aRetryFinishesWithTheKeptMethodsAndAsksNoSource() = runTest {
        val store = open()
        val method = recoveryKey()
        val stranger = Counting(source(recoveryKey()))
        durable.failWriteAfter(1)
        assertFailsWith<IllegalStateException> { store.mint(Random(1), listOf(source(method))) }
        val failed = handles().single()
        val first = incepted(failed)
        val pendingAfterFailure = store.pending()
        val retried = store.mint(Random(2), listOf(stranger))
        val graph = store.graph(first) ?: fail("no graph")
        val handlesAfterRetry = handles()
        val reopened = open()
        assertAll(
            { assertEquals(1, durable.failures, "the rig: the write after the plan's failed") },
            { assertEquals(emptyList(), pendingAfterFailure, "a key the next mint finishes from its plan is not pending: reclaiming it would ask again") },
            { assertEquals(first, retried.id, "the first call's plan finishes it") },
            { assertEquals(0, stranger.asks, "the retry asked no source") },
            { assertTrue(graph.namesARecoveryMethod(method)) },
            { assertEquals(listOf<RecordedRecovery>(RecordedRecovery.P256(method)), store.recoveryMethods(first)) },
            { assertEquals(listOf(failed), handlesAfterRetry, "no second key") },
            { assertEquals(listOf(first), reopened.personas().map { it.id }) },
        )
    }

    /**
     * A crash after the key signed the inception and before the persona's write: the next [open]
     * binds the persona from its inception, with the methods the plan kept (#3958). The throw lands
     * right after the key's commit, so the plan is the only place the methods are.
     */
    @Test
    fun aMintCutShortAfterItsKeySignedKeepsItsMethodsAcrossAReopen() = runTest {
        val failing = FailingSign(keys, medium)
        failing.after = true
        val passkey = RecordedRecovery.Passkey(recoveryKey(), "a.example", byteArrayOf(7, 7))
        assertFailsWith<IllegalStateException> { open(failing).mint(Random(1), listOf(RecoveryKeySource { passkey })) }
        val first = incepted(handles().single())
        val next = open()
        val pendingAfterReopen = next.pending()
        val reopenedAgain = open()
        assertAll(
            { assertEquals(listOf(first), next.personas().map { it.id }, "the rig: open binds it from its inception") },
            { assertEquals(listOf<RecordedRecovery>(passkey), next.recoveryMethods(first), "with its passkey, rpId and credential id") },
            { assertEquals(listOf<RecordedRecovery>(passkey), reopenedAgain.recoveryMethods(first), "written back, so the next open has it too") },
            { assertEquals(emptyList(), pendingAfterReopen) },
        )
    }

    /**
     * A crash after the plan was kept and before the key signed: the next process's mint finishes it
     * on the same key with the kept methods, and asks its own sources nothing (#3958).
     */
    @Test
    fun aMintCutShortBeforeItsKeySignedIsFinishedAfterAReopenWithoutAskingAgain() = runTest {
        val failing = FailingSign(keys, medium)
        failing.before = true
        val passkey = RecordedRecovery.Passkey(recoveryKey(), "a.example", byteArrayOf(8))
        assertFailsWith<IllegalStateException> { open(failing).mint(Random(1), listOf(RecoveryKeySource { passkey })) }
        val bare = handles().single()
        val headAfterCrash = keys.personaKey(bare)?.lastSigned()
        val fresh = Counting(RecoveryKeySource { RecordedRecovery.Passkey(recoveryKey(), "a.example", byteArrayOf(9)) })
        val next = open()
        val plansAfterReopen = keptPlans()
        val pendingAfterReopen = next.pending()
        val minted = next.mint(Random(2), listOf(fresh))
        val handlesAfter = handles()
        assertAll(
            { assertNull(headAfterCrash, "the rig: the key never signed") },
            { assertEquals(listOf(bare), plansAfterReopen, "the rig: the plan outlived the crash") },
            { assertEquals(emptyList(), pendingAfterReopen, "a key with a kept plan is the next mint's, not pending: reclaiming it would ask again") },
            { assertEquals(bare, minted.key.handle, "finished on the key the first process made") },
            { assertEquals(0, fresh.asks, "no source asked again: no second passkey") },
            { assertEquals(listOf<RecordedRecovery>(passkey), next.recoveryMethods(minted.id)) },
            { assertEquals(listOf(bare), handlesAfter, "no second key") },
        )
    }

    @Test
    fun aRetryWithRecoveryAgainstAnInceptionWithNoneThrows() = runTest {
        val store = open()
        val stranger = recoveryKey()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val refused = assertFailsWith<UnfinishedMintException> { store.mint(Random(2), listOf(source(stranger))) }
        store.reclaimPending(failed)
        val fresh = store.mint(Random(3))
        val handlesAfter = handles()
        val reopened = reopened()
        assertAll(
            { assertEquals(failed, refused.handle) },
            { assertNotEquals(failed, fresh.key.handle, "reclaiming it lets the next mint make a new key") },
            { assertEquals(listOf(fresh.key.handle), handlesAfter) },
            { assertEquals(listOf(fresh.id), reopened) },
        )
    }

    @Test
    fun twoConcurrentRetriesFinishTheFirstOnceAndMintOneMore() = runTest {
        val gated = GatedRead(keys)
        val store = open(gated)
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val first = incepted(failed)
        gated.arm()
        val a = async { store.mint(Random(2)) }
        runCurrent()
        val waited = gated.waited
        val pendingWhileFinishing = store.pending()
        val b = async { store.mint(Random(3)) }
        runCurrent()
        gated.release()
        val minted = listOf(a.await(), b.await())
        val handlesAfter = handles().toSet()
        val pendingAfter = store.pending()
        val reopened = reopened()
        assertAll(
            { assertTrue(waited, "the rig: the first retry was inside its key read when the second started") },
            { assertEquals(emptyList(), pendingWhileFinishing, "a key a retry is finishing is busy, not pending") },
            { assertEquals(first, minted[0].id, "the first retry finishes the first persona") },
            { assertNotEquals(first, minted[1].id, "the second, finding it taken, mints its own") },
            { assertEquals(setOf(failed, minted[1].key.handle), handlesAfter, "two calls, two keys") },
            { assertEquals(emptyList(), pendingAfter) },
            { assertEquals(minted.map { it.id }.toSet(), reopened.toSet()) },
        )
    }

    @Test
    fun aRetryAfterTheAppAdoptedTheKeyReturnsThatPersona() = runTest {
        val store = open()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val key = keys.personaKey(failed) ?: fail("no key")
        val inception = PersonaStatement.decode(key.lastSigned() ?: fail("no head")) as? Inception ?: fail("not an inception")
        val adopted = store.adopt(key, PersonaGraph.of(inception, scheme) ?: fail("does not verify")) ?: fail("not adopted")
        val retried = store.mint(Random(2))
        val handlesAfter = handles()
        val reopened = reopened()
        assertAll(
            { assertEquals(inception.persona, adopted.id, "the rig: adopt bound the key as its persona") },
            { assertEquals(adopted.id, retried.id) },
            { assertEquals(adopted.localDeviceId, retried.localDeviceId, "the persona as held, not made again") },
            { assertEquals(listOf(failed), handlesAfter) },
            { assertEquals(listOf(adopted.id), reopened) },
        )
    }

    @Test
    fun forgetAllBetweenAFailureAndTheRetryMintsAFreshPersona() = runTest {
        val store = open()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val first = incepted(failed)
        store.forgetAll()
        val handlesAfterForget = handles()
        val fresh = store.mint(Random(2))
        val handlesAfter = handles()
        val reopened = reopened()
        assertAll(
            { assertEquals(emptyList(), handlesAfterForget, "the rig: the forget erased the key") },
            { assertNotEquals(first, fresh.id) },
            { assertEquals(listOf(fresh.key.handle), handlesAfter) },
            { assertEquals(listOf(fresh.id), reopened) },
        )
    }

    @Test
    fun forgetPersonasBetweenAFailureAndTheRetryMintsAFreshPersona() = runTest {
        val store = open()
        store.mint(Random(1))
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(2)) }
        val first = incepted(store.pending().single())
        store.forgetPersonas()
        val handlesAfterForget = handles()
        val fresh = store.mint(Random(3))
        val handlesAfter = handles()
        val reopened = reopened()
        assertAll(
            { assertEquals(emptyList(), handlesAfterForget, "the rig: the forget erased the key") },
            { assertNotEquals(first, fresh.id) },
            { assertEquals(listOf(fresh.key.handle), handlesAfter) },
            { assertEquals(listOf(fresh.id), reopened) },
        )
    }

    /**
     * A retry waiting on its recovery source while a forget erases its key, as on a passkey prompt.
     * The first mint's plan write is the one that fails, so the key signed nothing and no plan was
     * kept: the retry asks its source again, and waits there.
     */
    private suspend fun TestScope.retryRacing(forget: suspend (PersonaStore) -> Unit, forgetFirst: GatedListing? = null) {
        val listing = forgetFirst ?: GatedListing(keys)
        val store = open(listing)
        val prompt = Prompt(recoveryKey())
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1), listOf(prompt)) }
        val failed = handles().single()
        val headAfterFailure = keys.personaKey(failed)?.lastSigned()
        if (forgetFirst != null) forgetFirst.arm()
        val forgetting = if (forgetFirst != null) async { forget(store) } else null
        runCurrent()
        prompt.arm()
        val retry = async { assertFailsWith<IllegalStateException> { store.mint(Random(2), listOf(prompt)) } }
        runCurrent()
        val promptWaited = prompt.waited
        forgetFirst?.release() ?: forget(store)
        forgetting?.await()
        val handlesAfterForget = handles()
        prompt.release()
        val refused = retry.await()
        val personasAfterRetry = store.personas().map { it.id }
        val fresh = store.mint(Random(3), listOf(prompt))
        val handlesAfter = handles()
        val reopened = reopened()
        assertAll(
            { assertNull(headAfterFailure, "the rig: the first mint's key signed nothing") },
            { assertTrue(promptWaited, "the rig: the retry was waiting on its recovery source") },
            { assertTrue(forgetFirst == null || forgetFirst.waited, "the rig: the forget had marked the store before the retry read its key") },
            { assertFalse(failed in handlesAfterForget, "the rig: the forget erased the key") },
            { assertTrue("forget" in refused.message.orEmpty(), refused.message) },
            { assertEquals(emptyList(), personasAfterRetry, "the retry binds nothing to the erased key") },
            { assertNotEquals(failed, fresh.key.handle, "the next mint makes a new key") },
            { assertEquals(listOf(fresh.key.handle), handlesAfter.filter { it != failed }) },
            { assertEquals(listOf(fresh.id), reopened) },
        )
    }

    @Test
    fun forgetPersonasDuringARetryRefusesIt() = runTest { retryRacing({ it.forgetPersonas() }) }

    @Test
    fun forgetAllDuringARetryRefusesIt() = runTest { retryRacing({ it.forgetAll() }) }

    /** The retry reads its key after the forget marked the store, and writes after the forget lifted it. */
    @Test
    fun aForgetThatMarkedBeforeTheRetryReadItsKeyStillRefusesIt() = runTest {
        retryRacing({ it.forgetPersonas() }, forgetFirst = GatedListing(keys))
    }

    @Test
    fun forgetPersonasWhileAFreshMintIsUnderWayRefusesIt() = runTest {
        val gated = GatedSign(keys)
        val store = open(gated)
        gated.arm()
        val minting = async { assertFailsWith<IllegalStateException> { store.mint(Random(1)) } }
        runCurrent()
        val signedAndWaiting = gated.waited
        val made = handles().single()
        store.forgetPersonas()
        val handlesAfterForget = handles()
        gated.release()
        val refused = minting.await()
        val personasAfter = store.personas()
        val fresh = store.mint(Random(2))
        val handlesAfter = handles()
        val reopened = reopened()
        assertAll(
            { assertTrue(signedAndWaiting, "the rig: the mint had signed its inception and not yet written") },
            { assertEquals(emptyList(), handlesAfterForget, "the rig: the forget erased its key ${made.value}") },
            { assertTrue("forget" in refused.message.orEmpty(), refused.message) },
            { assertEquals(emptyList(), personasAfter, "nothing bound to the erased key") },
            { assertEquals(listOf(fresh.key.handle), handlesAfter, "the next mint drops the gone key and makes a new one") },
            { assertEquals(listOf(fresh.id), reopened) },
        )
    }

    @Test
    fun aRetryAfterTheAdoptedPersonaMovedToAnotherKeyReturnsIt() = runTest {
        val store = open()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val adopted = adoptUnfinished(store, failed)
        val next = keys.newPersonaKey()
        if (store.endorse(adopted.id, adopted.key, next.id, next.sealingKey, DeviceRank.Trusted) !is PersonaWrite.Written) fail("not endorsed")
        val moved = store.adopt(next, store.graph(adopted.id) ?: fail("no graph")) ?: fail("not moved")
        val retried = store.mint(Random(2))
        val pendingAfter = store.pending()
        val handlesAfter = handles().toSet()
        assertAll(
            { assertEquals(next.handle, moved.key.handle, "the rig: the persona moved to another key") },
            { assertEquals(adopted.id, retried.id, "the retry is finished, not refused") },
            { assertEquals(next.handle, retried.key.handle, "under the persona's current key") },
            { assertEquals(2, retried.generation) },
            { assertEquals(emptyList(), pendingAfter) },
            { assertEquals(setOf(failed, next.handle), handlesAfter, "no new key") },
        )
    }

    @Test
    fun aRetryAfterAForgetOfTheAdoptedPersonaStoppedPartwayMintsAnew() = runTest {
        val grants = FailingGrants(keys)
        val store = open(grants)
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        val adopted = adoptUnfinished(store, failed)
        grants.failNext = true
        val stopped = assertFailsWith<IllegalStateException> { store.forget(adopted.id) }
        val fresh = store.mint(Random(2))
        val again = store.mint(Random(3))
        assertAll(
            { assertEquals(FailingGrants.MESSAGE, stopped.message, "the rig: the forget stopped partway") },
            { assertNotEquals(adopted.id, fresh.id, "the retry drops the persona being forgotten and mints anew") },
            { assertNotEquals(failed, fresh.key.handle) },
            { assertNotEquals(fresh.id, again.id, "and the mint after it is not held up") },
        )
    }

    /** The app adopts the unfinished key under [handle] as the persona its inception names. */
    private suspend fun adoptUnfinished(store: PersonaStore, handle: PersonaKeyHandle): StoredPersona {
        val key = keys.personaKey(handle) ?: fail("no key")
        val inception = PersonaStatement.decode(key.lastSigned() ?: fail("no head")) as? Inception ?: fail("not an inception")
        return store.adopt(key, PersonaGraph.of(inception, scheme) ?: fail("does not verify")) ?: fail("not adopted")
    }

    @Test
    fun aRetryThatCannotReadTheKeyKeepsItUnfinished() = runTest {
        val store = open()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        medium.damage(failed)
        val refused = assertFailsWith<UnreadableMintKeyException> { store.mint(Random(2)) }
        val again = assertFailsWith<UnreadableMintKeyException> { store.mint(Random(3)) }
        val handlesAfterRefusal = handles()
        val pendingAfterRefusal = store.pending()
        store.reclaimPending(refused.handle)
        val fresh = store.mint(Random(4))
        val handlesAfter = handles()
        assertAll(
            { assertEquals(failed, refused.handle, "the refusal names the key to reclaim") },
            { assertTrue("read-back" in refused.cause?.message.orEmpty(), "the key store's refusal is the cause: ${refused.cause}") },
            { assertEquals(failed, again.handle, "and it stays unfinished") },
            { assertEquals(listOf(failed), handlesAfterRefusal, "no second key while the first may hold a persona") },
            { assertEquals(listOf(failed), pendingAfterRefusal) },
            { assertEquals(listOf(fresh.key.handle), handlesAfter, "reclaiming it lets the next mint through") },
        )
    }

    /**
     * A kept plan on a key that never reads back holds every mint up, across a reopen, and
     * [PersonaStore.pending] does not list the key: the handle the refusal names is the way out.
     * Reclaiming it erases the key and drops its plan, from the bytes too, and the next mint asks its
     * sources again.
     */
    @Test
    fun aPlannedKeyThatNeverReadsBackIsReclaimedByTheHandleTheRefusalNames() = runTest {
        val method = recoveryKey()
        val (planned) = planOnAnUnsignedKey(RecordedRecovery.Passkey(method, "a.example", byteArrayOf(3)))
        medium.damage(planned)
        val store = open()
        val refused = assertFailsWith<UnreadableMintKeyException> { store.mint(Random(2)) }
        val again = assertFailsWith<UnreadableMintKeyException> { store.mint(Random(3)) }
        val pendingWhileRefused = store.pending()
        store.reclaimPending(refused.handle)
        val plansAfterReclaim = keptPlans()
        val namedAfterReclaim = bytesName(method)
        val fresh = Counting(source(recoveryKey()))
        val minted = store.mint(Random(4), listOf(fresh))
        val handlesAfter = handles()
        assertAll(
            { assertEquals(planned, refused.handle, "the refusal names the planned key") },
            { assertEquals(planned, again.handle, "every mint is held up by it") },
            { assertEquals(emptyList(), pendingWhileRefused, "a planned key is not pending") },
            { assertEquals(emptyList(), plansAfterReclaim, "reclaiming it drops its plan") },
            { assertFalse(namedAfterReclaim, "and the plan's method is gone from the bytes") },
            { assertEquals(1, fresh.asks, "so the next mint asks its sources again") },
            { assertEquals(listOf(minted.key.handle), handlesAfter, "on a new key") },
        )
    }

    /**
     * A planned key that signed something other than its inception will never be finished by a mint,
     * so the mint that finds it drops its plan, and the key is listed as pending for the app's check.
     * No public call has a planned key sign anything but its inception, so the rig signs an
     * endorsement about a persona this device does not hold through the key directly: the open leaves
     * such a key unbound, with its plan.
     */
    @Test
    fun aPlannedKeyThatSignedSomethingElseLosesItsPlanAndIsPending() = runTest {
        val (planned) = planOnAnUnsignedKey(RecordedRecovery.P256(recoveryKey()))
        val elsewhere = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }, scheme)
            .mint(Random(7)).id
        signEndorsementWith(planned, elsewhere)
        val store = open()
        val plansBefore = keptPlans()
        val pendingBefore = store.pending()
        val minted = store.mint(Random(2))
        val plansAfter = keptPlans()
        val pendingAfter = store.pending()
        assertAll(
            { assertEquals(listOf(planned), plansBefore, "the rig: the open kept the plan") },
            { assertEquals(emptyList(), pendingBefore, "the rig: so the key was not pending yet") },
            { assertNotEquals(planned, minted.key.handle, "the rig: the mint could not finish it") },
            { assertEquals(emptyList(), plansAfter, "its plan is dropped") },
            { assertEquals(listOf(planned), pendingAfter, "and the key is pending") },
        )
    }

    /** [PersonaStore.forgetPersonas] drops every kept plan: a recovery `did:key` stays on no disk. */
    @Test
    fun forgetPersonasDropsEveryPlan() = runTest {
        val held = open().mint(Random(9))
        val method = recoveryKey()
        val (planned) = planOnAnUnsignedKey(RecordedRecovery.Passkey(method, "a.example", byteArrayOf(4)))
        val namedBefore = bytesName(method)
        open().forgetPersonas()
        val plansAfter = keptPlans()
        val namedAfter = bytesName(method)
        val handlesAfter = handles()
        val personasAfter = open().personas()
        assertAll(
            { assertTrue(namedBefore, "the rig: the plan's method was on disk") },
            { assertEquals(emptyList(), plansAfter, "no plan is kept") },
            { assertFalse(namedAfter, "the plan's method is gone from the bytes") },
            { assertFalse(planned in handlesAfter, "the planned key is erased") },
            { assertFalse(held.key.handle in handlesAfter) },
            { assertEquals(emptyList(), personasAfter) },
        )
    }

    /**
     * [PersonaStore.forget] of a persona drops the plan on an unbound key whose last statement is
     * about that persona, with the key. No public call leaves a planned key signing for a held
     * persona, so the rig signs an endorsement through the key directly, and forgets on the store the
     * mint threw on: a reopen would bind the key to the persona and drop the plan before the forget.
     */
    @Test
    fun forgetOfAPersonaDropsThePlanOfAKeyThatSignedForIt() = runTest {
        val held = open().mint(Random(9))
        val method = recoveryKey()
        val (planned, store) = planOnAnUnsignedKey(RecordedRecovery.P256(method))
        signEndorsementWith(planned, held.id)
        val plansBefore = keptPlans()
        store.forget(held.id)
        val plansAfter = keptPlans()
        val namedAfter = bytesName(method)
        val handlesAfter = handles()
        assertAll(
            { assertEquals(listOf(planned), plansBefore, "the rig: the plan is kept, the key unbound") },
            { assertEquals(emptyList(), plansAfter, "the forget dropped the plan") },
            { assertFalse(namedAfter, "the plan's method is gone from the bytes") },
            { assertFalse(planned in handlesAfter, "the key that signed for the persona is erased") },
        )
    }

    @Test
    fun aKillAfterTheKeyIsMadeLeavesItPendingAndTheNextProcessMintsAnew() = runTest {
        val failing = FailingSign(keys, medium)
        failing.before = true
        assertFailsWith<IllegalStateException> { open(failing).mint(Random(1)) }
        val bare = handles().single()
        val next = open()
        val pending = next.pending()
        val minted = next.mint(Random(2))
        val reopened = reopened()
        assertAll(
            { assertEquals(listOf(bare), pending, "a key with no head is pending, never bound") },
            { assertNotEquals(bare, minted.key.handle, "a new process does not know the key was a mint's") },
            { assertEquals(listOf(minted.id), reopened, "and one persona") },
        )
    }

    @Test
    fun aKillAfterTheInceptionIsSignedIsBoundAtTheNextOpen() = runTest {
        val failing = FailingSign(keys, medium)
        failing.after = true
        assertFailsWith<IllegalStateException> { open(failing).mint(Random(1)) }
        val failed = handles().single()
        val first = incepted(failed)
        val next = open()
        val pending = next.pending()
        assertAll(
            { assertEquals(listOf(first), next.personas().map { it.id }, "open binds it from its inception") },
            { assertEquals(emptyList(), pending) },
        )
    }

    @Test
    fun aKillAfterTheWriteLeavesThePersona() = runTest {
        val minted = open().mint(Random(1))
        val next = open()
        val listed = handles()
        val pending = next.pending()
        assertAll(
            { assertEquals(listOf(minted.id), next.personas().map { it.id }) },
            { assertEquals(listOf(minted.key.handle), listed) },
            { assertEquals(emptyList(), pending) },
        )
    }

    /**
     * A durable store whose next write, or the one after [failWriteAfter]'s count of good ones, can
     * be made to fail, changing nothing. A mint with recovery methods writes twice: its pending plan,
     * then the persona.
     */
    private class FailingWrites : DurableStore {
        private val inner = InMemoryDurableStore()
        private var goodBeforeFailure = -1
        var failures = 0
            private set

        fun failNextWrite() = failWriteAfter(0)

        fun failWriteAfter(goodWrites: Int) {
            goodBeforeFailure = goodWrites
        }

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (goodBeforeFailure == 0) {
                goodBeforeFailure = -1
                failures++
                throw IllegalStateException("the test store refused a write")
            }
            if (goodBeforeFailure > 0) goodBeforeFailure--
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    /**
     * A key store whose next new key's [PersonaDeviceKey.signNext] fails once: [before] its write
     * (the medium refuses it, and the key keeps no head), or [after] it (the head is kept, and a
     * caller's `withTimeout` lands). A key read back through [personaKey] signs as usual.
     */
    private class FailingSign(private val inner: DeviceKeyStore, private val medium: InMemoryDeviceKeyStore.Medium) : DeviceKeyStore by inner {
        var before = false
        var after = false

        override suspend fun newPersonaKey(): PersonaDeviceKey {
            val key = inner.newPersonaKey()
            val failBefore = before.also { before = false }
            val failAfter = after.also { after = false }
            return object : PersonaDeviceKey by key {
                override suspend fun signNext(
                    compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
                    wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
                ): SignedNext {
                    if (failBefore) medium.failNextWrite()
                    val signed = key.signNext(compose, wire)
                    if (failAfter) throw IllegalStateException(AFTER)
                    return signed
                }
            }
        }

        companion object {
            const val AFTER = "thrown from outside the store, after the commit"
        }
    }

    /** [inner], counting how often it is asked: a passkey source asked twice makes two passkeys. */
    private class Counting(private val inner: RecoveryKeySource) : RecoveryKeySource {
        var asks = 0
            private set

        override suspend fun methodFor(salt: ByteArray): RecordedRecovery {
            asks++
            return inner.methodFor(salt)
        }
    }

    /** A recovery source whose next ask, once [arm]ed, waits until [release]: a passkey prompt. */
    private class Prompt(private val key: DidKey) : RecoveryKeySource {
        private val gate = CompletableDeferred<Unit>()
        private var armed = false
        var waited = false
            private set

        fun arm() {
            armed = true
        }

        fun release() {
            gate.complete(Unit)
        }

        override suspend fun methodFor(salt: ByteArray): RecordedRecovery {
            if (armed) {
                armed = false
                waited = true
                gate.await()
            }
            return RecordedRecovery.P256(key)
        }
    }

    /** A key store whose next [personaKeyHandles], once [arm]ed, waits until [release]. */
    private class GatedListing(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        private val gate = CompletableDeferred<Unit>()
        private var armed = false
        var waited = false
            private set

        fun arm() {
            armed = true
        }

        fun release() {
            gate.complete(Unit)
        }

        override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
            if (armed) {
                armed = false
                waited = true
                gate.await()
            }
            return inner.personaKeyHandles()
        }
    }

    /** A key store whose next new key, once [arm]ed, waits after it signs until [release]. */
    private class GatedSign(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        private val gate = CompletableDeferred<Unit>()
        private var armed = false
        var waited = false
            private set

        fun arm() {
            armed = true
        }

        fun release() {
            gate.complete(Unit)
        }

        override suspend fun newPersonaKey(): PersonaDeviceKey {
            val key = inner.newPersonaKey()
            val waits = armed.also { armed = false }
            return object : PersonaDeviceKey by key {
                override suspend fun signNext(
                    compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
                    wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
                ): SignedNext {
                    val signed = key.signNext(compose, wire)
                    if (waits) {
                        waited = true
                        gate.await()
                    }
                    return signed
                }
            }
        }
    }

    /** A key store whose next [forgetGrants], once [failNext] is set, throws and erases nothing. */
    private class FailingGrants(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var failNext = false

        override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>) {
            if (failNext) {
                failNext = false
                throw IllegalStateException(MESSAGE)
            }
            inner.forgetGrants(persona, keys)
        }

        companion object {
            const val MESSAGE = "the test key store refused to forget the passes"
        }
    }

    /** A key store whose next [personaKey] waits until [release], so a test can hold a call inside it. */
    private class GatedRead(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        private val gate = CompletableDeferred<Unit>()
        private var armed = false
        var waited = false
            private set

        fun arm() {
            armed = true
        }

        fun release() {
            gate.complete(Unit)
        }

        override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? {
            if (armed) {
                armed = false
                waited = true
                gate.await()
            }
            return inner.personaKey(handle)
        }
    }
}
