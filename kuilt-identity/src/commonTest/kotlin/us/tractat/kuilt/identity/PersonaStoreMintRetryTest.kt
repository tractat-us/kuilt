@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class) // runCurrent

package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

    private fun source(key: DidKey) = RecoveryKeySource { key }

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

    @Test
    fun aRetryWithOtherRecoveryThrowsAndTheFirstRecoveryFinishesIt() = runTest {
        val store = open()
        val method = recoveryKey()
        val stranger = recoveryKey()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1), listOf(source(method))) }
        val failed = handles().single()
        val first = incepted(failed)
        val other = assertFailsWith<UnfinishedMintException> { store.mint(Random(2), listOf(source(stranger))) }
        val none = assertFailsWith<UnfinishedMintException> { store.mint(Random(3)) }
        val pendingAfterRefusals = store.pending()
        val handlesAfterRefusals = handles()
        val retried = store.mint(Random(4), listOf(source(method)))
        val graph = store.graph(first) ?: fail("no graph")
        val handlesAfterRetry = handles()
        assertAll(
            { assertEquals(failed, other.handle) },
            { assertEquals(first, other.persona) },
            { assertEquals(first, none.persona, "an empty recovery does not match an inception with a commitment") },
            { assertEquals(listOf(failed), pendingAfterRefusals, "a refused retry keeps it unfinished") },
            { assertEquals(listOf(failed), handlesAfterRefusals, "and makes no key") },
            { assertEquals(first, retried.id, "the first call's recovery finishes it") },
            { assertTrue(graph.namesARecoveryMethod(method)) },
            { assertEquals(listOf(failed), handlesAfterRetry) },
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

    @Test
    fun aRetryThatCannotReadTheKeyKeepsItUnfinished() = runTest {
        val store = open()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mint(Random(1)) }
        val failed = handles().single()
        medium.damage(failed)
        val refused = assertFailsWith<IllegalStateException> { store.mint(Random(2)) }
        val handlesAfterRefusal = handles()
        val pendingAfterRefusal = store.pending()
        store.reclaimPending(failed)
        val fresh = store.mint(Random(3))
        val handlesAfter = handles()
        assertAll(
            { assertTrue("read-back" in refused.message.orEmpty(), refused.message) },
            { assertEquals(listOf(failed), handlesAfterRefusal, "no second key while the first may hold a persona") },
            { assertEquals(listOf(failed), pendingAfterRefusal) },
            { assertEquals(listOf(fresh.key.handle), handlesAfter, "reclaiming it lets the next mint through") },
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

    /** A durable store whose next write can be made to fail, changing nothing. */
    private class FailingWrites : DurableStore {
        private val inner = InMemoryDurableStore()
        private var failNext = false
        var failures = 0
            private set

        fun failNextWrite() {
            failNext = true
        }

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (failNext) {
                failNext = false
                failures++
                throw IllegalStateException("the test store refused a write")
            }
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
