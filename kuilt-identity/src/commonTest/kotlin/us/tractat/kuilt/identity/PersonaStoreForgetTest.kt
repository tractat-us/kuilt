@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [PersonaStore]'s local recovery index, [PersonaStore.forget] and [PersonaStore.forgetAll], over a
 * durable store and a key store that outlive the [PersonaStore] that opened them.
 */
class PersonaStoreForgetTest {
    private val scheme = FakeKeyScheme(Random(3941))
    private val medium = InMemoryDeviceKeyStore.Medium()
    private val keys = Rigged(InMemoryDeviceKeyStore.over(medium, scheme) { newSealingKey() })
    private val durable = FlakyDurableStore()

    private suspend fun newSealingKey(): PersonaSealingKey = PersonaSealingKey(scheme.generate().id.compressedPoint())

    private suspend fun open(keys: DeviceKeyStore = this.keys): PersonaStore = PersonaStore.open(durable, keys, scheme)

    private suspend fun method(): DidKey = scheme.generate().id

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    // ── The recovery index ───────────────────────────────────────────────────

    @Test
    fun methodServingTwoPersonasIsNotOnlyEither() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        val shared = method()
        val onlyA = method()
        store.recordRecovery(a.id, shared, credentialId = byteArrayOf(1, 2, 3))
        store.recordRecovery(b.id, shared)
        store.recordRecovery(a.id, onlyA)
        val reopened = open()
        assertAll(
            { assertEquals(listOf(onlyA), store.recoveryMethodsServingOnly(a.id), "the shared method serves b too") },
            { assertEquals(emptyList(), store.recoveryMethodsServingOnly(b.id), "b's one method serves a too") },
            { assertEquals(listOf(onlyA), reopened.recoveryMethodsServingOnly(a.id), "the index survives a reopen") },
            {
                val kept = reopened.recoveryMethods(a.id).single { it.method == shared }
                assertContentEquals(byteArrayOf(1, 2, 3), kept.credentialId, "with its credential id")
            },
            { assertNull(reopened.recoveryMethods(b.id).single().credentialId, "and none where none was given") },
        )
    }

    @Test
    fun recordingAMethodAgainReplacesItsCredentialId() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val m = method()
        store.recordRecovery(a.id, m, byteArrayOf(1))
        store.recordRecovery(a.id, m, byteArrayOf(2))
        assertAll(
            { assertEquals(1, open().recoveryMethods(a.id).size) },
            { assertContentEquals(byteArrayOf(2), open().recoveryMethods(a.id).single().credentialId) },
        )
    }

    @Test
    fun recordRecoveryRefusesAPersonaNotHeldAndABadCredentialId() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val stranger = PersonaStore.open(InMemoryDurableStore(), keysOver(), scheme).mint(Random(9)).id
        val m = method()
        assertAll(
            { assertFailsWith<IllegalArgumentException> { store.recordRecovery(stranger, m) } },
            { assertFailsWith<IllegalArgumentException> { store.recordRecovery(a.id, m, ByteArray(0)) } },
            { assertFailsWith<IllegalArgumentException> { store.recordRecovery(a.id, m, ByteArray(1024)) } },
            { assertEquals(emptyList(), store.recoveryMethods(a.id), "nothing was recorded") },
        )
    }

    @Test
    fun indexIsLocalAndNeverInAStatement() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val graphBefore = assertNotNull(store.graph(a.id))
        val headBefore = a.key.lastSigned()
        val signsBefore = keys.signs
        val m = method()
        val credential = byteArrayOf(7, 7, 7, 7, 7, 7, 7, 7)
        store.recordRecovery(a.id, m, credential)
        val graphAfter = assertNotNull(store.graph(a.id))
        val wires = graphAfter.statements.map { it.wire }
        assertAll(
            { assertEquals(listOf(m), store.recoveryMethods(a.id).map { it.method }, "rig: the method is recorded") },
            { assertEquals(graphBefore.statements.map { it.hash }, graphAfter.statements.map { it.hash }, "no statement was added") },
            { assertContentEquals(headBefore, a.key.lastSigned(), "the key signed nothing") },
            { assertEquals(signsBefore, keys.signs, "nothing was signed at all") },
            { assertTrue(wires.none { containsBytes(it, m.compressedPoint()) }, "the method's key is in no statement") },
            { assertTrue(wires.none { containsBytes(it, credential) }, "nor its credential id") },
        )
    }

    // ── Forgetting one persona ───────────────────────────────────────────────

    /**
     * Two generations of this device's key for one persona: the first adopted, revoked by the minting
     * device, the second adopted after it. Forgetting erases both keys and heads, the graph, the local
     * device id and the recovery index, and nothing in the durable store names any of them.
     */
    @Test
    fun forgetDropsEveryGenerationsKeyHeadAndLocalDeviceId() = runTest {
        val x = PersonaStore.open(InMemoryDurableStore(), keysOver(), scheme)
        val minted = x.mint(Random(1))
        val y = open()
        val y1 = keys.newPersonaKey()
        x.merge(minted.id, listOf(written(assertNotNull(x.graph(minted.id)).endorse(minted.key, y1.id, y1.sealingKey, DeviceRank.Trusted))))
        assertNotNull(y.adopt(y1, assertNotNull(x.graph(minted.id))))
        x.merge(minted.id, listOf(written(assertNotNull(x.graph(minted.id)).revoke(minted.key, y1.id))))
        val y2 = keys.newPersonaKey()
        x.merge(minted.id, listOf(written(assertNotNull(x.graph(minted.id)).endorse(minted.key, y2.id, y2.sealingKey, DeviceRank.Trusted))))
        val second = assertNotNull(y.adopt(y2, assertNotNull(x.graph(minted.id))))
        y.recordRecovery(minted.id, method())
        val other = y.mint(Random(2))
        val before = keys.personaKeyHandles().toSet()

        y.forget(minted.id)

        val reopened = open()
        val bytes = durable.peek() ?: fail("nothing stored")
        assertAll(
            { assertEquals(2, second.generation, "rig: two generations") },
            { assertEquals(setOf(y1.handle, y2.handle, other.key.handle), before, "rig: both generations' keys were kept") },
            { assertEquals(listOf(other.key.handle), keys.personaKeyHandles(), "both keys and heads are gone, the other persona's stays") },
            { assertNull(y.graph(minted.id)) },
            { assertEquals(listOf(other.id), y.personas().map { it.id }) },
            { assertEquals(emptyList(), y.recoveryMethods(minted.id)) },
            { assertEquals(listOf(other.id), reopened.personas().map { it.id }, "and it stays gone after a reopen") },
            { assertNull(reopened.graph(minted.id)) },
            { assertNull(reopened.tombstone(minted.id), "a persona not retired leaves no tombstone") },
            { assertFalse(containsBytes(bytes, second.localDeviceId.encodeToByteArray()), "its local device id is gone") },
            { assertFalse(containsBytes(bytes, inceptionHash(x, minted.id)), "no statement of it is left") },
            { assertFalse(containsBytes(bytes, y1.handle.value.encodeToByteArray()) || containsBytes(bytes, y2.handle.value.encodeToByteArray()), "nor its handles") },
        )
    }

    @Test
    fun forgetKeepsARetiredPersonasTombstone() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val sibling = scheme.generate().id
        store.merge(p.id, listOf(written(assertNotNull(store.graph(p.id)).endorse(p.key, sibling, newSealingKey(), DeviceRank.Ordinary))))
        val retirement = written(assertNotNull(store.graph(p.id)).retire(p.key))
        store.merge(p.id, listOf(retirement))
        store.recordRecovery(p.id, method())

        store.forget(p.id)

        val reopened = open()
        val tombstone = assertNotNull(reopened.tombstone(p.id))
        assertAll(
            { assertTrue(tombstone.isRetired, "the tombstone is retired") },
            { assertTrue(tombstone.statements.any { it.hash == retirement.hash }, "and holds the retirement") },
            { assertTrue(assertNotNull(store.tombstone(p.id)).isRetired, "the store that forgot has it too") },
            { assertNull(reopened.graph(p.id), "the graph is gone") },
            { assertEquals(emptyList(), reopened.personas()) },
            { assertEquals(emptyList(), keys.personaKeyHandles(), "the key is gone") },
            { assertEquals(emptyList(), reopened.recoveryMethods(p.id), "and the index") },
        )
    }

    /**
     * Forgetting tells no one: the key signs nothing, no pass is kept, and another device's graph of
     * the persona is as it was. The control is that the same persona is not retired.
     */
    @Test
    fun forgetPublishesNothing() = runTest {
        val x = PersonaStore.open(InMemoryDurableStore(), keysOver(), scheme)
        val minted = x.mint(Random(1))
        val y = open()
        val y1 = keys.newPersonaKey()
        x.merge(minted.id, listOf(written(assertNotNull(x.graph(minted.id)).endorse(minted.key, y1.id, y1.sealingKey, DeviceRank.Trusted))))
        assertNotNull(y.adopt(y1, assertNotNull(x.graph(minted.id))))
        val xBefore = assertNotNull(x.graph(minted.id)).statements.map { it.hash }
        val grantsBefore = keys.grants()
        val signsBefore = keys.signs

        y.forget(minted.id)

        assertAll(
            { assertEquals(signsBefore, keys.signs, "no statement was signed") },
            { assertEquals(grantsBefore, keys.grants(), "no pass was kept") },
            { assertEquals(xBefore, assertNotNull(x.graph(minted.id)).statements.map { it.hash }, "the other device's graph is as it was") },
            { assertFalse(assertNotNull(x.graph(minted.id)).isRetired, "the persona is not retired") },
            { assertNull(y.tombstone(minted.id), "and leaves no tombstone here") },
        )
    }

    @Test
    fun forgetErasesTheKeysNoPersonaNamesThatSignedForIt() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        // A key endorsed for this persona that signed for it, and was never adopted here: no persona names it.
        val stray = keys.newPersonaKey()
        store.merge(p.id, listOf(written(assertNotNull(store.graph(p.id)).endorse(p.key, stray.id, stray.sealingKey, DeviceRank.Trusted))))
        written(assertNotNull(store.graph(p.id)).endorse(stray, scheme.generate().id, newSealingKey(), DeviceRank.Ordinary))
        val unrelated = keys.newPersonaKey()
        val pendingBefore = store.pending().toSet()

        store.forget(p.id)

        assertAll(
            { assertEquals(setOf(stray.handle, unrelated.handle), pendingBefore, "rig: both were pending") },
            { assertEquals(listOf(unrelated.handle), keys.personaKeyHandles(), "the key that signed for it is gone, the other stays") },
        )
    }

    @Test
    fun forgettingAPersonaNotHeldDoesNothing() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val elsewhere = PersonaStore.open(InMemoryDurableStore(), keysOver(), scheme).mint(Random(2)).id
        val before = durable.peek()
        store.forget(elsewhere)
        store.forget(a.id)
        store.forget(a.id)
        assertAll(
            { assertNotNull(before, "rig: the store was written") },
            { assertEquals(emptyList(), store.personas(), "the held one is gone, and twice changed nothing more") },
        )
    }

    // ── A failure and a crash midway ─────────────────────────────────────────

    @Test
    fun aFailedForgetWriteChangesNothingAndARetryRedoesIt() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        store.recordRecovery(p.id, method())
        val bytesBefore = durable.peek()
        durable.failNextWrite()

        assertFailsWith<IllegalStateException> { store.forget(p.id) }
        val afterFailure = Triple(store.personas().map { it.id }, keys.personaKeyHandles(), durable.peek())
        store.forget(p.id)

        assertAll(
            { assertEquals(1, durable.failures, "rig: the write failed") },
            { assertEquals(listOf(p.id), afterFailure.first, "the persona is still held") },
            { assertEquals(listOf(p.key.handle), afterFailure.second, "its key is still kept") },
            { assertContentEquals(bytesBefore, afterFailure.third, "the store is as it was") },
            { assertEquals(1, open().recoveryMethods(p.id).size, "rig: a reopen before the retry would still see it") },
        )
        assertAll(
            { assertEquals(emptyList(), store.personas(), "the retry forgets it") },
            { assertEquals(emptyList(), keys.personaKeyHandles()) },
            { assertNull(open().graph(p.id)) },
        )
    }

    /**
     * The key store throws while the keys are being erased, after the passes went: a crash midway.
     * The persona is already gone from the store that forgot, and the next open finishes the erase.
     */
    @Test
    fun aForgetCutShortIsFinishedByTheNextOpen() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val other = store.mint(Random(2))
        val host = scheme.generate()
        val pass = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(p.id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY)
        keys.keepGrant(pass)
        keys.failNextForgetPersonaKey = true

        val crash = runCatchingIse { store.forget(p.id) }
        val afterCrash = Triple(store.personas().map { it.id }, keys.personaKeyHandles().toSet(), keys.grants())

        val reopened = open()

        assertAll(
            { assertEquals(Rigged.MESSAGE, crash?.message, "rig: the erase failed midway") },
            { assertEquals(setOf(p.key.handle, other.key.handle), afterCrash.second, "rig: so the key was still kept") },
            { assertEquals(emptyList(), afterCrash.third, "rig: after its passes went") },
            { assertEquals(listOf(other.id), afterCrash.first, "the persona is already gone from the store that forgot") },
            { assertEquals(listOf(other.key.handle), keys.personaKeyHandles(), "the reopen erases the key") },
            { assertEquals(listOf(other.id), reopened.personas().map { it.id }) },
            { assertNull(reopened.graph(p.id)) },
            { assertFalse(containsBytes(durable.peek() ?: fail("nothing stored"), p.localDeviceId.encodeToByteArray()), "and the record") },
        )
    }

    // ── Forgetting everything ────────────────────────────────────────────────

    @Test
    fun forgetAllLeavesNothingNamingAnyPersona() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        store.recordRecovery(a.id, method(), byteArrayOf(1))
        store.merge(b.id, listOf(written(assertNotNull(store.graph(b.id)).retire(b.key))))
        store.forget(b.id)
        durable.failNextWrite()
        runCatchingIse { store.mint(Random(3)) } // a persona whose key is pending
        val host = scheme.generate()
        keys.keepGrant(Grant.issue(host, GrantAuthority.Persona(a.id, host.id), GrantSubject.Key(keys.deviceKey().id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY))
        val before = Triple(store.tombstone(b.id), store.pending().size, keys.grants().size)

        store.forgetAll()

        val reopened = open()
        assertAll(
            { assertNotNull(before.first, "rig: a tombstone was kept") },
            { assertEquals(1, before.second, "rig: a key was pending") },
            { assertEquals(1, before.third, "rig: a pass issued in a persona's name was kept") },
            { assertNull(durable.read(PersonaStore.DEFAULT_STORE_KEY), "the durable store holds no entry") },
            { assertEquals(emptyList(), keys.personaKeyHandles(), "nor the key store a persona key") },
            { assertEquals(emptyList(), keys.grants(), "nor a pass") },
            { assertNull(medium.key, "nor the device key") },
            { assertEquals(emptyList(), store.personas()) },
            { assertNull(store.tombstone(b.id)) },
            { assertEquals(emptyList(), store.recoveryMethods(a.id)) },
            { assertEquals(emptyList(), reopened.personas()) },
            { assertNull(reopened.tombstone(b.id)) },
            { assertEquals(emptyList(), reopened.pending()) },
        )
    }

    @Test
    fun aForgetAllCutShortIsFinishedByTheNextOpen() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        keys.failNextForget = true

        val crash = runCatchingIse { store.forgetAll() }
        val afterCrash = Triple(keys.personaKeyHandles(), durable.peek(), runCatchingIse { store.mint(Random(2)) })

        val reopened = open()
        assertAll(
            { assertEquals(Rigged.MESSAGE, crash?.message, "rig: the key store's forget failed") },
            { assertEquals(listOf(a.key.handle), afterCrash.first, "rig: so the key was still kept") },
            { assertFalse(containsBytes(afterCrash.second ?: fail("nothing stored"), a.localDeviceId.encodeToByteArray()), "the mark names no persona") },
            { assertTrue("forgetAll" in afterCrash.third?.message.orEmpty(), "and every other change refuses while it stands") },
            { assertEquals(emptyList(), keys.personaKeyHandles(), "the reopen erases the key") },
            { assertNull(durable.read(PersonaStore.DEFAULT_STORE_KEY), "and the store") },
            { assertEquals(emptyList(), reopened.personas()) },
        )
    }

    @Test
    fun aFailedForgetAllWriteChangesNothing() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val bytesBefore = durable.peek()
        durable.failNextWrite()

        assertFailsWith<IllegalStateException> { store.forgetAll() }

        assertAll(
            { assertEquals(1, durable.failures, "rig: the write failed") },
            { assertEquals(listOf(a.id), store.personas().map { it.id }) },
            { assertEquals(listOf(a.key.handle), keys.personaKeyHandles()) },
            { assertContentEquals(bytesBefore, durable.peek()) },
        )
    }

    // ── Tombstones and the layout ────────────────────────────────────────────

    /**
     * A backup brings back the key of a retired persona this device forgot, with its inception as its
     * head: it does not bring the persona back. Without the tombstone the inception alone would make a
     * new, unretired graph at the next open, and a graph from before the retirement would adopt it.
     */
    @Test
    fun aRestoredKeyOfAForgottenRetiredPersonaStaysPending() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val record = assertNotNull(medium.read(p.key.handle), "rig: the key's record")
        val beforeRetirement = assertNotNull(store.graph(p.id))
        store.merge(p.id, listOf(written(beforeRetirement.retire(p.key))))
        store.forget(p.id)
        val restored = medium.add(record)

        val reopened = open()
        val restoredKey = assertNotNull(keys.personaKey(restored))
        assertAll(
            { assertTrue(assertNotNull(reopened.tombstone(p.id)).isRetired, "rig: the tombstone is kept") },
            { assertEquals(p.key.id, restoredKey.id, "rig: the restored key is the persona's own") },
            { assertEquals(listOf(restored), reopened.pending(), "the key stays pending") },
            { assertNull(reopened.graph(p.id), "and binds to nothing") },
            { assertNull(reopened.adopt(restoredKey, beforeRetirement), "nor can a graph from before the retirement adopt it") },
            { assertNull(reopened.graph(p.id), "which leaves the persona forgotten") },
        )
    }

    @Test
    fun aStoreTheFirstBuildWroteStillOpensAndIsRewritten() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val v1 = versionOne(p, assertNotNull(store.graph(p.id)))
        val old = InMemoryDurableStore().also { it.write(PersonaStore.DEFAULT_STORE_KEY, v1) }
        val reopened = PersonaStore.open(old, keys, scheme)
        assertAll(
            { assertEquals(listOf(p.id), reopened.personas().map { it.id }) },
            { assertEquals(p.localDeviceId, reopened.personas().single().localDeviceId) },
            { assertEquals(emptyList(), reopened.recoveryMethods(p.id)) },
            { assertEquals(2.toByte(), assertNotNull(old.read(PersonaStore.DEFAULT_STORE_KEY))[3], "written back as version 2") },
        )
    }

    // ── Fixtures ─────────────────────────────────────────────────────────────

    private fun keysOver(): DeviceKeyStore = InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { newSealingKey() }

    private fun inceptionHash(store: PersonaStore, persona: PersonaId): ByteArray =
        assertNotNull(store.graph(persona)).statements.filterIsInstance<Inception>().single().hash.bytes

    private suspend fun runCatchingIse(block: suspend () -> Unit): IllegalStateException? = try {
        block()
        null
    } catch (e: IllegalStateException) {
        currentCoroutineContext().ensureActive()
        e
    }

    /** The bytes the first build of [PersonaStore] wrote for [persona] alone: layout version 1. */
    private fun versionOne(persona: StoredPersona, graph: PersonaGraph): ByteArray {
        val out = ArrayList<Byte>()
        fun u32(v: Int) = (0 until 4).forEach { out += (v ushr (8 * (3 - it))).toByte() }
        fun statements(list: List<PersonaStatement>) {
            u32(list.size)
            list.forEach { s ->
                u32(s.wire.size)
                out.addAll(s.wire.toList())
            }
        }
        out.addAll("KPS".encodeToByteArray().toList())
        out += 1
        u32(1)
        out.addAll(persona.localDeviceId.encodeToByteArray().toList())
        out.addAll(persona.key.handle.value.encodeToByteArray().toList())
        u32(persona.generation)
        u32(0)
        statements(graph.statements.sortedBy { it.hash })
        statements(graph.held)
        return out.toByteArray()
    }

    /**
     * A key store that counts the statements its persona keys sign, and whose next
     * [forgetPersonaKey] or [forget], once armed, throws before erasing anything.
     */
    private class Rigged(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var failNextForgetPersonaKey = false
        var failNextForget = false
        var signs = 0
            private set

        override suspend fun newPersonaKey(): PersonaDeviceKey = counting(inner.newPersonaKey())

        override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = inner.personaKey(handle)?.let(::counting)

        override suspend fun forgetPersonaKey(handle: PersonaKeyHandle) {
            if (failNextForgetPersonaKey) {
                failNextForgetPersonaKey = false
                throw IllegalStateException(MESSAGE)
            }
            inner.forgetPersonaKey(handle)
        }

        override suspend fun forget() {
            if (failNextForget) {
                failNextForget = false
                throw IllegalStateException(MESSAGE)
            }
            inner.forget()
        }

        private fun counting(key: PersonaDeviceKey): PersonaDeviceKey = object : PersonaDeviceKey by key {
            override suspend fun signNext(
                compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
                wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
            ): SignedNext = key.signNext(compose, wire).also { signs++ }
        }

        companion object {
            const val MESSAGE = "the key store failed to erase"
        }
    }

    /** A durable store whose next write can be made to fail, changing nothing. */
    private class FlakyDurableStore : DurableStore {
        private val inner = InMemoryDurableStore()
        private var failNext = false
        var failures = 0
            private set

        fun failNextWrite() {
            failNext = true
        }

        suspend fun peek(): ByteArray? = inner.read(PersonaStore.DEFAULT_STORE_KEY)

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

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { at -> needle.indices.all { haystack[at + it] == needle[it] } }
}
