@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Two overlapping forgets and a mint or an adopt (#4117). The forget that lifts its mark first clears
 * the store's shared mark while the other is still erasing; a write that starts after that lift, and
 * whose key the second forget then erases, must not commit before the second forget lifts its own
 * mark. Each test forces that interleaving with key-store hooks, on one test dispatcher:
 *
 * 1. the second forget marks, and stops in a key-store call just before it lists or erases keys;
 * 2. inside that call the first forget runs whole: marks, erases, lifts;
 * 3. the writer starts, makes or reads its key, and waits;
 * 4. the second forget erases the writer's key, and, before it lifts, lets the writer commit.
 *
 * A [PersonaStore.forget] of one persona against a [PersonaStore.mint] is not here: a forget of
 * persona A erases only the keys bound to A and the unbound keys whose last statement is about A,
 * and a new mint's key has signed nothing but the inception of a new persona. The one key of a mint
 * that A's forget can erase is an unfinished mint's key the app has since adopted as A's. A mint
 * that finishes such a key binds nothing new: it finds the key bound already, writes nothing, and
 * answers A under its current key, or `null` (mint anew) while A is being forgotten or once it is
 * gone.
 *
 * The `forgetAll(keep)` tests are #4309's: which of two overlapping wipes goes on, and which of them
 * lifts the mark, with a crash between the two.
 */
class PersonaStoreOverlappingForgetsTest {
    private val scheme = FakeKeyScheme(Random(4117))
    private val keys = Gated(InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { newSealingKey() })
    private val durable = Hooked()

    private suspend fun newSealingKey(): PersonaSealingKey = PersonaSealingKey(scheme.generate().id.compressedPoint())

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys, scheme)

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    // ── forgetAll ‖ forgetAll ────────────────────────────────────────────────

    @Test
    fun aMintTheLaterForgetAllErasesIsRefused() = runTest {
        val store = open()
        store.mint(Random(1))
        lateinit var writer: Paused<StoredPersona>
        keys.beforeForget = {
            store.forgetAll()
            writer = paused({ keys.afterSign = it }) { store.mint(Random(2)) }
            keys.afterForget = { writer.finish() }
        }

        store.forgetAll()

        assertRefusedAndNothingBound(store, writer, MINT)
    }

    @Test
    fun anAdoptTheLaterForgetAllErasesIsRefused() = runTest {
        val store = open()
        store.mint(Random(1))
        val elsewhere = otherDevice()
        lateinit var writer: Paused<StoredPersona?>
        keys.beforeForget = {
            store.forgetAll()
            val k = keys.newPersonaKey()
            val graph = elsewhere.endorse(k)
            writer = paused({ keys.afterLastSigned = it }) { store.adopt(k, graph) }
            keys.afterForget = { writer.finish() }
        }

        store.forgetAll()

        assertRefusedAndNothingBound(store, writer, ADOPT)
    }

    // ── forgetAll(keep) ‖ forgetAll(keep) ────────────────────────────────────

    /**
     * A forgetAll keeping less than one under way is refused (#4309 review), and the one under way
     * keeps what it began keeping.
     */
    @Test
    fun aForgetAllKeepingLessThanOneUnderWayIsRefused() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        var refused: IllegalStateException? = null
        keys.beforeForget = { refused = assertFailsWith<IllegalStateException> { store.forgetAll(keep = setOf(a.id)) } }

        store.forgetAll(keep = setOf(a.id, b.id))

        val live = keys.personaKeyHandles().toSet()
        val held = store.personas().map { it.id }.toSet()
        val reopened = open().personas().map { it.id }.toSet()
        assertAll(
            { assertTrue(b.id.value in refused?.message.orEmpty(), "the later forgetAll is refused, naming what the standing one keeps: $refused") },
            { assertEquals(setOf(a.id, b.id), held, "both kept personas are held") },
            { assertEquals(setOf(a.id, b.id), reopened, "and after a reopen") },
            { assertEquals(setOf(a.key.handle, b.key.handle), live, "with their keys") },
        )
    }

    /**
     * Three forgetAlls and a crash (#4309 review). Q marks keeping a and b and stops in the key store's
     * erase; there P, keeping the same, runs whole and lifts; then R, keeping only a, marks and stops
     * before its erase. Q erases, sparing b, and reaches its lift under R's mark. Lifting R's mark
     * there would leave b's key with no mark to finish its erase once the process dies before R's
     * erase, which the test does by cancelling R at its stop. Q leaves R's mark to R, so the next open
     * finishes it.
     */
    @Test
    fun aForgetAllDoesNotLiftALaterMarkThatKeepsLess() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        val stopped = CompletableDeferred<Unit>()
        var lifted = false
        lateinit var later: Job
        keys.beforeForget = {
            store.forgetAll(keep = setOf(a.id, b.id))
            lifted = durable.peek()?.let { PersonaStoreLayout.decode(it) }?.wiping == false
            keys.beforeForget = {
                stopped.complete(Unit)
                awaitCancellation()
            }
            later = launch { store.forgetAll(keep = setOf(a.id)) }
            stopped.await()
        }

        store.forgetAll(keep = setOf(a.id, b.id))
        val spared = keys.personaKeyHandles().toSet()
        later.cancelAndJoin()

        val reopened = open().personas().map { it.id }
        val live = keys.personaKeyHandles()
        assertAll(
            { assertTrue(lifted, "rig: the same keep ran whole inside the first erase and lifted the mark") },
            { assertTrue(stopped.isCompleted, "rig: the forgetAll keeping less marked and stopped before its erase") },
            { assertTrue(b.key.handle in spared, "rig: the first erase spared b's key") },
            { assertEquals(listOf(a.id), reopened, "the next open finishes the standing wipe, keeping a") },
            { assertEquals(listOf(a.key.handle), live, "and erases b's key") },
        )
    }

    /**
     * A forgetAll whose mark a forgetPersonas under way rewrites still lifts it (#4309 review). The
     * forgetPersonas marks; while its write is in flight a forgetAll queues on the store's lock and
     * marks next, keeping nothing (every persona is being forgotten already); the forgetPersonas,
     * finishing, then rewrites that mark. What the forgetAll finds at its lift is no longer the state
     * it wrote, but keeps what its erase spared (nothing), so the lift is its own. Leaving it would
     * refuse every change until the next open.
     */
    @Test
    fun aForgetAllLiftsItsMarkAfterAForgetPersonasUnderWayRewritesIt() = runTest {
        val store = open()
        store.mint(Random(1))
        lateinit var wipe: Deferred<Unit>
        durable.beforeWrite = {
            wipe = async { store.forgetAll() }
            yield()
        }

        store.forgetPersonas()
        wipe.await()

        val marks = durable.written.count { PersonaStoreLayout.decode(it)?.wiping == true }
        val refused = try {
            store.mint(Random(2))
            null
        } catch (failure: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            failure
        }
        assertAll(
            { assertTrue(marks >= 2, "rig: the forgetAll's mark was written and then rewritten, $marks wiping writes") },
            { assertNull(refused, "the mark is lifted, so a mint goes on") },
        )
    }

    // ── forgetPersonas ‖ forgetPersonas ──────────────────────────────────────

    /** The store starts empty, so the later forget's first listing is its sweep of unbound keys. */
    @Test
    fun aMintTheLaterForgetPersonasErasesIsRefused() = runTest {
        val store = open()
        lateinit var writer: Paused<StoredPersona>
        keys.beforeHandles = {
            store.forgetPersonas()
            writer = paused({ keys.afterSign = it }) { store.mint(Random(2)) }
            keys.afterForgetKey = writer.handle to { writer.finish() }
        }

        store.forgetPersonas()

        assertRefusedAndNothingBound(store, writer, MINT)
    }

    @Test
    fun anAdoptTheLaterForgetPersonasErasesIsRefused() = runTest {
        val store = open()
        val elsewhere = otherDevice()
        lateinit var writer: Paused<StoredPersona?>
        keys.beforeHandles = {
            store.forgetPersonas()
            val k = keys.newPersonaKey()
            val graph = elsewhere.endorse(k)
            writer = paused({ keys.afterLastSigned = it }) { store.adopt(k, graph) }
            keys.afterForgetKey = k.handle to { writer.finish() }
        }

        store.forgetPersonas()

        assertRefusedAndNothingBound(store, writer, ADOPT)
    }

    // ── forget(A) ‖ forget(A) ────────────────────────────────────────────────

    /**
     * The adopt's key is made after the first forget lifts, endorsed by another device's key for A, and
     * signs for A, so the later forget's sweep of unbound keys naming A erases it.
     */
    @Test
    fun anAdoptIntoAThatTheLaterForgetOfAErasesIsRefused() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val other = InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { newSealingKey() }.newPersonaKey()
        written(store.endorse(a.id, a.key, other.id, other.sealingKey, DeviceRank.Trusted))
        val graph = assertNotNull(store.graph(a.id))
        lateinit var writer: Paused<StoredPersona?>
        keys.beforeHandles = {
            store.forget(a.id)
            val k = keys.newPersonaKey()
            val withK = graph.merge(listOf(written(graph.endorse(other, k.id, k.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))), scheme).graph
            val signedByK = withK.merge(listOf(written(withK.endorse(k, scheme.generate().id, newSealingKey(), DeviceRank.Ordinary, recoveryIndex = emptyList()))), scheme).graph
            writer = paused({ keys.afterLastSigned = it }) { store.adopt(k, signedByK) }
            keys.afterForgetKey = k.handle to { writer.finish() }
        }

        store.forget(a.id)

        assertRefusedAndNothingBound(store, writer, ADOPT)
    }

    // ── A forget that erases nothing refuses nothing ─────────────────────────

    /**
     * A forget of a persona this device does not hold, run whole while a mint holds its key, leaves the
     * mint alone: refusing it would cost a retry, and a mint with recovery methods asks for each passkey
     * again.
     */
    @Test
    fun aForgetOfAPersonaNotHeldDoesNotRefuseAMintUnderWay() = runTest {
        val store = open()
        val stranger = otherDevice().persona.id
        var forgot = false
        keys.afterSign = {
            store.forget(stranger)
            forgot = true
        }

        val minted = store.mint(Random(2))

        assertAll(
            { assertTrue(forgot, "rig: the forget ran while the mint held its key") },
            { assertEquals(listOf(minted.id), store.personas().map { it.id }, "the mint is kept") },
        )
    }

    /**
     * A forgetPersonas that runs whole after a mint read the epoch and before it made its key finds no
     * key to erase, so it cannot have erased the mint's, and the mint is kept.
     */
    @Test
    fun aForgetPersonasThatErasedNothingDoesNotRefuseAMintUnderWay() = runTest {
        val store = open()
        var forgot = false
        keys.beforeNewKey = {
            store.forgetPersonas()
            forgot = true
        }

        val minted = store.mint(Random(2))

        assertAll(
            { assertTrue(forgot, "rig: the forgetPersonas ran before the mint made its key") },
            { assertEquals(listOf(minted.id), store.personas().map { it.id }, "the mint is kept") },
        )
    }

    // ── Fixtures ─────────────────────────────────────────────────────────────

    private suspend fun assertRefusedAndNothingBound(store: PersonaStore, writer: Paused<*>, call: String) {
        val outcome = writer.result.await()
        val live = keys.personaKeyHandles().toSet()
        val held = store.personas()
        val reopened = open().personas()
        assertAll(
            { assertTrue(writer.gated, "rig: the $call stopped holding its key") },
            { assertTrue(writer.finished, "rig: the later forget erased that key and let the $call go on before it lifted") },
            { assertTrue(writer.handle !in live, "rig: the $call's key is erased") },
            {
                assertTrue(
                    "a forget ran while this $call was under way" in outcome.exceptionOrNull()?.message.orEmpty(),
                    "the $call is refused: $outcome",
                )
            },
            { assertEquals(emptyList(), held.filter { it.key.handle !in live }, "nothing here is bound to an erased key") },
            { assertEquals(emptyList(), reopened.filter { it.key.handle !in live }, "nor after a reopen") },
        )
    }

    /** A write started by [paused], stopped holding its key until [finish]. */
    private class Paused<T>(
        val result: Deferred<Result<T>>,
        private val release: CompletableDeferred<Unit>,
        private val key: CompletableDeferred<PersonaKeyHandle>,
    ) {
        var finished = false
            private set

        /** Whether the write reached its stop, rather than ending before it. */
        val gated: Boolean get() = key.isCompleted

        /** The handle of the key the write stopped holding. */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val handle: PersonaKeyHandle get() = key.getCompleted()

        /** Lets the write go on, and waits for it to end. */
        suspend fun finish() {
            finished = true
            release.complete(Unit)
            result.await()
        }
    }

    /**
     * Starts [write], with the stop [arm] installs, and returns once the write has reached it or
     * ended. An [IllegalStateException] is the write's answer, not the test's.
     */
    private suspend fun <T> CoroutineScope.paused(
        arm: (suspend (PersonaDeviceKey) -> Unit) -> Unit,
        write: suspend () -> T,
    ): Paused<T> {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val key = CompletableDeferred<PersonaKeyHandle>()
        arm { held ->
            key.complete(held.handle)
            reached.complete(Unit)
            release.await()
        }
        val result = async {
            try {
                Result.success(write())
            } catch (failure: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                Result.failure(failure)
            } finally {
                reached.complete(Unit)
            }
        }
        reached.await()
        if (!key.isCompleted) fail("rig: the write ended before it held its key: ${result.await()}")
        return Paused(result, release, key)
    }

    /** Another device, with its own stores, holding a persona it can endorse this device's keys into. */
    private inner class OtherDevice(private val store: PersonaStore, val persona: StoredPersona) {
        /** [persona]'s graph with [key] endorsed by this other device. */
        suspend fun endorse(key: PersonaDeviceKey): PersonaGraph {
            written(store.endorse(persona.id, persona.key, key.id, key.sealingKey, DeviceRank.Trusted))
            return assertNotNull(store.graph(persona.id))
        }
    }

    /** Another device that minted a persona of its own. */
    private suspend fun otherDevice(): OtherDevice {
        val store = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { newSealingKey() }, scheme)
        return OtherDevice(store, store.mint(Random(9)))
    }

    /**
     * A key store with one-shot hooks, each cleared before it runs: before its next listing, before it
     * makes its next key, before its next whole erase, after that erase, after it erases one handle,
     * and on a key it handed out, after that key's next signature or its next read of its last
     * statement.
     */
    private class Gated(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var beforeHandles: (suspend () -> Unit)? = null
        var beforeNewKey: (suspend () -> Unit)? = null
        var beforeForget: (suspend () -> Unit)? = null
        var afterForget: (suspend () -> Unit)? = null
        var afterForgetKey: Pair<PersonaKeyHandle, suspend () -> Unit>? = null
        var afterSign: (suspend (PersonaDeviceKey) -> Unit)? = null
        var afterLastSigned: (suspend (PersonaDeviceKey) -> Unit)? = null

        override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
            beforeHandles?.let { hook ->
                beforeHandles = null
                hook()
            }
            return inner.personaKeyHandles()
        }

        override suspend fun forget(keep: Set<KeptPersona>) {
            beforeForget?.let { hook ->
                beforeForget = null
                hook()
            }
            inner.forget(keep)
            afterForget?.let { hook ->
                afterForget = null
                hook()
            }
        }

        override suspend fun forgetPersonaKey(handle: PersonaKeyHandle) {
            inner.forgetPersonaKey(handle)
            afterForgetKey?.takeIf { it.first == handle }?.let { (_, hook) ->
                afterForgetKey = null
                hook()
            }
        }

        override suspend fun newPersonaKey(): PersonaDeviceKey {
            beforeNewKey?.let { hook ->
                beforeNewKey = null
                hook()
            }
            return hooked(inner.newPersonaKey())
        }

        override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = inner.personaKey(handle)?.let(::hooked)

        private fun hooked(key: PersonaDeviceKey): PersonaDeviceKey = object : PersonaDeviceKey by key {
            override suspend fun signNext(
                compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
                wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
            ): SignedNext = key.signNext(compose, wire).also {
                afterSign?.let { hook ->
                    afterSign = null
                    hook(key)
                }
            }

            override suspend fun lastSigned(): ByteArray? = key.lastSigned().also {
                afterLastSigned?.let { hook ->
                    afterLastSigned = null
                    hook(key)
                }
            }
        }
    }

    /** A durable store that keeps every write it takes, with a one-shot hook before the next one. */
    private class Hooked(private val inner: DurableStore = InMemoryDurableStore()) : DurableStore by inner {
        var beforeWrite: (suspend () -> Unit)? = null
        val written = mutableListOf<ByteArray>()

        suspend fun peek(): ByteArray? = inner.read(PersonaStore.DEFAULT_STORE_KEY)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            beforeWrite?.let { hook ->
                beforeWrite = null
                hook()
            }
            inner.write(key, bytes)
            written += bytes
        }
    }

    private companion object {
        const val MINT = "mint"
        const val ADOPT = "adopt"
    }
}
