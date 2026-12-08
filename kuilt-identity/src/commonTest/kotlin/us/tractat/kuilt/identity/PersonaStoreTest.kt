@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class) // runCurrent

package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [PersonaStore]: a device's personas, the handles they are bound to, their graphs and their local
 * device ids, over a durable store and a persona key store that both outlive the [PersonaStore] that
 * opened them, as a file and a Keychain outlive a process.
 */
class PersonaStoreTest {
    private val scheme = FakeKeyScheme(Random(3931))
    private val medium = InMemoryDeviceKeyStore.Medium()
    private val keys: DeviceKeyStore = keysOver(medium)
    private val durable = FlakyDurableStore()

    private fun keysOver(medium: InMemoryDeviceKeyStore.Medium): DeviceKeyStore =
        InMemoryDeviceKeyStore.over(medium, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }

    private suspend fun open(keys: DeviceKeyStore = this.keys, durable: DurableStore = this.durable): PersonaStore =
        PersonaStore.open(durable, keys, scheme)

    private suspend fun PersonaStore.mintOne(seed: Int = 1): StoredPersona = mint(Random(seed))

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    private fun stored(): ByteArray = durable.peek() ?: fail("nothing stored")

    private fun PersonaGraph.inception(): Inception = statements.filterIsInstance<Inception>().single()

    @Test
    fun mintedPersonaSurvivesReopen() = runTest {
        val minted = open().mintOne()
        val reopened = open()
        val read = reopened.personas().single()
        val head = read.key.lastSigned()
        assertAll(
            { assertEquals(minted.id, read.id) },
            { assertEquals(minted.key.handle, read.key.handle) },
            { assertEquals(1, read.generation) },
            { assertEquals(minted.localDeviceId, read.localDeviceId) },
            { assertEquals(setOf(minted.key.id), reopened.graph(minted.id)?.validKeys?.keys) },
            { assertContentEquals(reopened.graph(minted.id)?.inception()?.wire, head, "the inception is the key's head") },
        )
    }

    /**
     * The open that takes no scheme (#4164) checks in the key store's own: these keys are on a fake
     * scheme, whose signatures never verify as P-256, so an open that fell back to [KeyScheme.P256]
     * would refuse the mint's own inception.
     */
    @Test
    fun openWithoutASchemeChecksInTheKeyStoresScheme() = runTest {
        val minted = PersonaStore.open(durable, keys).mintOne()
        val reopened = PersonaStore.open(durable, keys).personas()
        val elsewhere = StoreKey("kuilt.identity.personas.elsewhere")
        val other = InMemoryDurableStore()
        PersonaStore.open(other, keysOver(InMemoryDeviceKeyStore.Medium()), elsewhere).mintOne()
        val underElsewhere = other.read(elsewhere)
        val underDefault = other.read(PersonaStore.DEFAULT_STORE_KEY)
        assertAll(
            { assertEquals(scheme, keys.keyScheme, "the rig's key store is on the fake scheme, not P-256") },
            { assertEquals(listOf(minted.id), reopened.map { it.id }) },
            { assertNotNull(underElsewhere, "the store key still picks where the store is kept") },
            { assertNull(underDefault) },
        )
    }

    @Test
    fun twoMintsAreTwoPersonasWithDistinctHandles() = runTest {
        val store = open()
        val a = store.mintOne(1)
        val b = store.mintOne(2)
        val reopened = open().personas()
        assertAll(
            { assertNotEquals(a.id, b.id) },
            { assertNotEquals(a.key.handle, b.key.handle) },
            { assertNotEquals(a.key.id, b.key.id) },
            { assertEquals(listOf(a.id, b.id).sortedBy { it.value }, reopened.map { it.id }) },
            { assertEquals(setOf(a.key.handle, b.key.handle), reopened.map { it.key.handle }.toSet()) },
        )
    }

    @Test
    fun handleIsNotDerivedFromThePersonaId() = runTest {
        val minted = open().mintOne()
        val hashHex = minted.key.lastSigned()?.let { PersonaStatement.decode(it) }?.hash?.bytes?.toHexString() ?: fail("no inception")
        val handle = minted.key.handle.value
        assertAll(
            { assertFalse(handle in minted.id.value, "the handle is not part of the id") },
            { assertFalse(handle in hashHex, "nor of the inception's hash") },
            { assertFalse(hashHex.startsWith(handle.take(8)), "nor shares its start") },
        )
    }

    @Test
    fun localDeviceIdIsRandomPerPersonaAndSurvivesReopen() = runTest {
        val store = open()
        val a = store.mintOne(1)
        val b = store.mintOne(2)
        val reopened = open().personas().associateBy { it.id }
        val wires = listOf(a, b).flatMap { p -> store.graph(p.id)?.statements.orEmpty().map { it.wire } }
        val hashes = listOf(a, b).flatMap { p -> store.graph(p.id)?.statements.orEmpty().map { it.hash.bytes.toHexString() } }
        val hex = Regex("[0-9a-f]{32}")
        assertAll(
            { assertNotEquals(a.localDeviceId, b.localDeviceId, "two personas, two ids") },
            { assertTrue(hex.matches(a.localDeviceId) && hex.matches(b.localDeviceId), "32 lowercase hex") },
            { assertEquals(a.localDeviceId, reopened[a.id]?.localDeviceId) },
            { assertEquals(b.localDeviceId, reopened[b.id]?.localDeviceId) },
            { assertTrue(listOf(a, b).none { it.localDeviceId == it.key.handle.value }, "not the handle") },
            {
                for (id in listOf(a.localDeviceId, b.localDeviceId)) {
                    assertTrue(hashes.none { id in it } && listOf(a.id, b.id).none { id in it.value }, "not derived from a persona's id")
                    assertTrue(wires.none { containsBytes(it, id.encodeToByteArray()) || containsBytes(it, id.hexToByteArray()) }, "in no statement")
                }
            },
        )
    }

    @Test
    fun adoptKeepsThePersonasLocalDeviceIdAcrossGenerations() = runTest {
        val two = TwoDevices()
        val first = two.adoptFirst()
        val second = two.revokeAndAdoptAgain()
        val reopened = PersonaStore.open(two.yDurable, two.yKeys, scheme).personas().single()
        assertAll(
            { assertEquals(1, first.generation) },
            { assertEquals(2, second.generation) },
            { assertEquals(first.localDeviceId, second.localDeviceId, "one id across generations") },
            { assertEquals(first.localDeviceId, reopened.localDeviceId) },
            { assertEquals(2, reopened.generation) },
            { assertNotEquals(two.x.localDeviceId, first.localDeviceId, "and not the other device's id for the persona") },
        )
    }

    @Test
    fun mergeIsKeptAndReadBack() = runTest {
        val store = open()
        val p = store.mintOne()
        val second = keys.newPersonaKey()
        val graph = store.graph(p.id) ?: fail("no graph")
        val endorsement = written(graph.endorse(p.key, second.id, second.sealingKey, DeviceRank.Ordinary, recoveryIndex = emptyList()))
        val merge = store.merge(p.id, listOf(endorsement))
        val reopened = open().graph(p.id)
        assertAll(
            { assertEquals(listOf(endorsement.hash), merge.added.map { it.hash }) },
            { assertEquals(DeviceRank.Ordinary, store.graph(p.id)?.validKeys?.get(second.id)) },
            { assertEquals(DeviceRank.Ordinary, reopened?.validKeys?.get(second.id), "kept") },
            { assertEquals(store.graph(p.id)?.statements?.map { it.wire.toList() }, reopened?.statements?.map { it.wire.toList() }) },
        )
    }

    @Test
    fun mergeIntoAPersonaNotHeldThrows() = runTest {
        val elsewhere = PersonaStore.open(InMemoryDurableStore(), keysOver(InMemoryDeviceKeyStore.Medium()), scheme).mintOne()
        val store = open()
        assertFailsWith<IllegalArgumentException> { store.merge(elsewhere.id, emptyList()) }
    }

    @Test
    fun adoptAfterRevocationIsTheNextGeneration() = runTest {
        val two = TwoDevices()
        val first = two.adoptFirst()
        val second = two.revokeAndAdoptAgain()
        val graph = two.y.graph(first.id) ?: fail("no graph")
        val staleBytes = two.yDurable.peek()
        val readoptRevoked = two.y.adopt(first.key, graph)
        val pending = two.y.pending()
        assertAll(
            { assertEquals(2, second.generation) },
            { assertEquals(second.key.handle, two.y.personas().single().key.handle, "the new key is current") },
            { assertFalse(graph.isValid(first.key.id), "the rig: the first key was revoked") },
            { assertNull(readoptRevoked, "a revoked key is not adopted") },
            { assertContentEquals(staleBytes, two.yDurable.peek(), "and nothing was written") },
            { assertEquals(listOf<PersonaKeyHandle>(), pending, "the revoked key is a former generation, not pending") },
        )
    }

    @Test
    fun adoptOfAKeyNotYetEndorsedKeepsNothing() = runTest {
        val two = TwoDevices()
        val graph = two.xGraph()
        val unendorsed = two.yKeys.newPersonaKey()
        val result = two.y.adopt(unendorsed, graph)
        val pending = two.y.pending()
        assertAll(
            { assertNull(result) },
            { assertEquals(emptyList(), two.y.personas()) },
            { assertNull(two.yDurable.peek(), "nothing written") },
            { assertEquals(listOf(unendorsed.handle), pending) },
        )
    }

    @Test
    fun unmappedHandleWithAHeadIsReBoundFromIt() = runTest {
        // An inception no store recorded: a mint whose last write was lost.
        val orphanFirst = keys.newPersonaKey()
        val orphanGraph = incept(orphanFirst, emptyList(), Random(2), scheme)
        // A key that signed for a persona the store holds, which the store never bound.
        val store = open()
        val p = store.mintOne()
        val k2 = keys.newPersonaKey()
        val k3 = keys.newPersonaKey()
        var graph = store.graph(p.id) ?: fail("no graph")
        graph = graph.merge(listOf(written(graph.endorse(p.key, k2.id, k2.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))), scheme).graph
        written(graph.endorse(k2, k3.id, k3.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        val reopened = open()
        val byId = reopened.personas().associateBy { it.id }
        val pending = reopened.pending()
        assertAll(
            { assertEquals(setOf(p.id, orphanGraph.persona), byId.keys) },
            { assertEquals(orphanFirst.handle, byId[orphanGraph.persona]?.key?.handle, "bound from its inception") },
            { assertEquals(1, byId[orphanGraph.persona]?.generation) },
            { assertEquals(p.key.handle, byId[p.id]?.key?.handle, "the current key stays current: it is still valid") },
            { assertTrue(reopened.graph(p.id)?.isValid(k3.id) == true, "k2's head and the endorsement before it were merged") },
            { assertEquals(listOf(k3.handle), pending, "k2 is bound; k3 has signed nothing, so it is pending") },
        )
    }

    @Test
    fun openMergesAWriteTheStoreNeverRecorded() = runTest {
        val store = open()
        val p = store.mintOne()
        val second = keys.newPersonaKey()
        // Written through the key, so it is the key's head, but never merged into the store.
        written((store.graph(p.id) ?: fail("no graph")).endorse(p.key, second.id, second.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        val before = store.graph(p.id)
        val reopened = open()
        val third = open()
        assertAll(
            { assertFalse(before?.isValid(second.id) == true, "the rig: the store had not seen it") },
            { assertTrue(reopened.graph(p.id)?.isValid(second.id) == true, "open merged the key's head") },
            { assertTrue(third.graph(p.id)?.isValid(second.id) == true, "and kept it") },
        )
    }

    @Test
    fun unmappedHandleWithoutAHeadIsPendingNotDeleted() = runTest {
        val bare = keys.newPersonaKey()
        val store = open()
        val again = open()
        val pendingFirst = store.pending()
        val pendingAgain = again.pending()
        val listed = keys.personaKeyHandles()
        assertAll(
            { assertEquals(listOf(bare.handle), pendingFirst) },
            { assertEquals(listOf(bare.handle), pendingAgain, "still there after another open") },
            { assertEquals(listOf(bare.handle), listed) },
            { assertEquals(emptyList(), store.personas()) },
        )
    }

    @Test
    fun degradedListingNeverDeletesAKey() = runTest {
        val store = open()
        val a = store.mintOne(1)
        val b = store.mintOne(2)
        val bare = keys.newPersonaKey()
        val storedBefore = stored()
        val degraded = open(keys = ListingNothing(keys))
        val after = open()
        val degradedPending = degraded.pending()
        val listed = keys.personaKeyHandles().toSet()
        val afterPending = after.pending()
        assertAll(
            { assertEquals(setOf(a.id, b.id), degraded.personas().map { it.id }.toSet(), "the map still names both") },
            { assertEquals(emptyList(), degradedPending) },
            { assertContentEquals(storedBefore, stored(), "nothing rewritten") },
            { assertEquals(setOf(a.key.handle, b.key.handle, bare.handle), listed, "no key deleted") },
            { assertEquals(setOf(a.id, b.id), after.personas().map { it.id }.toSet()) },
            { assertEquals(listOf(bare.handle), afterPending) },
        )
    }

    @Test
    fun reclaimPendingIsTheOnlyDelete() = runTest {
        val store = open()
        val p = store.mintOne()
        val bare = keys.newPersonaKey()
        val endorsed = keys.newPersonaKey()
        written(store.endorse(p.id, p.key, endorsed.id, endorsed.sealingKey, DeviceRank.Trusted))
        open()
        val handlesBeforeReclaim = keys.personaKeyHandles().toSet()
        val boundRefused = assertFailsWith<IllegalArgumentException> { store.reclaimPending(p.key.handle) }
        store.reclaimPending(bare.handle)
        val listedAfter = keys.personaKeyHandles().toSet()
        val pendingAfter = store.pending()
        assertAll(
            { assertEquals(setOf(p.key.handle, bare.handle, endorsed.handle), handlesBeforeReclaim, "mint, merge and open deleted nothing") },
            { assertTrue(boundRefused.message.orEmpty().contains("bound"), boundRefused.message) },
            { assertEquals(setOf(p.key.handle, endorsed.handle), listedAfter, "only the reclaimed key went") },
            { assertEquals(listOf(endorsed.handle), pendingAfter) },
        )
    }

    @Test
    fun oneDamagedRecordDoesNotHideTheOtherPersonas() = runTest {
        val store = open()
        val a = store.mintOne(1)
        val b = store.mintOne(2)
        val storedBefore = stored()
        medium.damage(a.key.handle)
        val reopened = open()
        val rig = assertFailsWith<IllegalStateException>("the rig: a's record refuses") { keys.personaKey(a.key.handle) }
        val pending = reopened.pending()
        assertAll(
            { assertTrue("read-back" in rig.message.orEmpty(), rig.message) },
            { assertEquals(listOf(b.id), reopened.personas().map { it.id }, "b is listed") },
            { assertNotNull(reopened.graph(a.id), "a's graph is still held") },
            { assertContentEquals(storedBefore, stored(), "and a's mapping is kept") },
            { assertEquals(emptyList(), pending, "a bound handle is never pending") },
        )
    }

    @Test
    fun damagedRecordThrowsIllegalStateStaysListedAndCanBeForgotten() = runTest {
        val bare = keys.newPersonaKey()
        val healthy = open().mintOne()
        medium.damage(bare.handle)
        val store = open()
        val refusal = assertFailsWith<IllegalStateException> { keys.personaKey(bare.handle) }
        val listedBefore = keys.personaKeyHandles().toSet()
        val pendingBefore = store.pending()
        store.reclaimPending(bare.handle)
        val listedAfter = keys.personaKeyHandles()
        assertAll(
            { assertTrue(refusal.message.orEmpty().contains("read-back"), refusal.message) },
            { assertEquals(setOf(bare.handle, healthy.key.handle), listedBefore, "still listed") },
            { assertEquals(listOf(bare.handle), pendingBefore) },
            { assertEquals(listOf(healthy.key.handle), listedAfter, "forgotten") },
            { assertEquals(listOf(healthy.id), store.personas().map { it.id }) },
        )
    }

    @Test
    fun afterAThrowFromOutsideTheStoreLastSignedIsTheSourceOfTruth() = runTest {
        val throwing = ThrowingAfterCommit(keys)
        val store = open(keys = throwing)
        val failure = assertFailsWith<IllegalStateException> { store.mintOne() }
        val key = throwing.made.single()
        val head = key.lastSigned()?.let { PersonaStatement.decode(it) }
        val pendingAfterThrow = store.pending()
        val reopened = open()
        val pendingAfterReopen = reopened.pending()
        assertAll(
            { assertEquals(ThrowingAfterCommit.MESSAGE, failure.message, "the rig: the throw came after the commit") },
            { assertIs<Inception>(head, "the key kept the inception") },
            { assertEquals(emptyList(), store.personas(), "this store did not record it") },
            { assertEquals(listOf(key.handle), pendingAfterThrow) },
            { assertEquals(listOf(head?.let { (it as Inception).persona }), reopened.personas().map { it.id }, "open binds it from lastSigned") },
            { assertEquals(emptyList(), pendingAfterReopen) },
        )
    }

    @Test
    fun aFailedWriteChangesNothingAndARetryRedoesIt() = runTest {
        val store = open()
        val p = store.mintOne()
        val second = keys.newPersonaKey()
        val endorsement = written((store.graph(p.id) ?: fail("no graph")).endorse(p.key, second.id, second.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        val storedBefore = stored()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.merge(p.id, listOf(endorsement)) }
        val afterFailure = store.graph(p.id)
        val storedAfterFailure = stored()
        val retry = store.merge(p.id, listOf(endorsement))
        val reopened = open()
        assertAll(
            { assertEquals(1, durable.failures, "the rig: one write failed") },
            { assertFalse(afterFailure?.isValid(second.id) == true, "the failed merge is not visible") },
            { assertContentEquals(storedBefore, storedAfterFailure, "nor stored") },
            { assertEquals(listOf(endorsement.hash), retry.added.map { it.hash }, "the retry redoes the whole merge") },
            { assertTrue(reopened.graph(p.id)?.isValid(second.id) == true, "and keeps it") },
        )
    }

    @Test
    fun aFailedMintWriteLeavesTheKeyPendingAndARetryFinishesIt() = runTest {
        val store = open()
        durable.failNextWrite()
        assertFailsWith<IllegalStateException> { store.mintOne() }
        val pending = store.pending()
        val retried = store.mintOne(2)
        val reopened = open().personas()
        assertAll(
            { assertEquals(1, durable.failures, "the rig: the mapping write failed") },
            { assertEquals(1, pending.size, "the key is pending, not lost") },
            { assertEquals(pending, listOf(retried.key.handle), "the retry finishes the failed mint on its key") },
            { assertEquals(listOf(retried.id), store.personas().map { it.id }) },
            { assertEquals(listOf(retried.id), reopened.map { it.id }, "and the next open finds one persona, not two") },
        )
    }

    @Test
    fun damagedStoreBytesThrowOnOpen() = runTest {
        open().mintOne()
        val good = stored()
        val cases = mapOf(
            "truncated" to good.copyOf(good.size - 1),
            "trailing byte" to good + byteArrayOf(0),
            "wrong magic" to good.copyOf().also { it[0] = 'X'.code.toByte() },
            "next version" to good.copyOf().also { it[3] = (it[3] + 1).toByte() },
            "unknown flags" to good.copyOf().also { it[4] = 3 },
            "empty" to ByteArray(0),
        )
        val results = cases.map { (name, bytes) ->
            val store = InMemoryDurableStore().also { it.write(PersonaStore.DEFAULT_STORE_KEY, bytes) }
            val failure = assertFailsWith<IllegalStateException>(name) { PersonaStore.open(store, keys, scheme) }
            Triple(name, failure.message.orEmpty(), store.read(PersonaStore.DEFAULT_STORE_KEY))
        }
        assertAll(
            *results.map { (name, message, after) ->
                {
                    assertTrue("not a persona store" in message, "$name: $message")
                    assertContentEquals(cases.getValue(name), after, "$name: left as it was")
                }
            }.toTypedArray(),
        )
    }

    @Test
    fun aStoreWhoseStatementsDoNotVerifyThrowsOnOpen() = runTest {
        open().mintOne()
        val storedBefore = stored()
        // Fake signatures, which P-256 refuses: what a store tampered with, or opened under the wrong scheme, reads as.
        val failure = assertFailsWith<IllegalStateException> { PersonaStore.open(durable, keys, KeyScheme.P256) }
        assertAll(
            { assertTrue("do not check out" in failure.message.orEmpty(), failure.message) },
            { assertContentEquals(storedBefore, stored(), "left as it was") },
        )
    }

    @Test
    fun adoptOfAKeyThisStoreDoesNotKeepThrows() = runTest {
        val two = TwoDevices()
        val graph = two.xGraph()
        // x's own key: valid in the graph, but kept in x's key store, not y's.
        val failure = assertFailsWith<IllegalArgumentException> { two.y.adopt(two.x.key, graph) }
        assertAll(
            { assertTrue("not one of this store's keys" in failure.message.orEmpty(), failure.message) },
            { assertTrue(graph.isValid(two.x.key.id), "the rig: the key speaks for the persona") },
            { assertEquals(emptyList(), two.y.personas()) },
            { assertNull(two.yDurable.peek(), "nothing written") },
        )
    }

    @Test
    fun adoptOfAKeyThatSignedForAnotherPersonaThrows() = runTest {
        val two = TwoDevices()
        val graph = two.xGraph()
        // A y key that incepted a persona of its own, and that x then endorsed into x's persona.
        val k = two.yKeys.newPersonaKey()
        val own = incept(k, emptyList(), Random(9), scheme)
        val endorsed = graph.merge(listOf(written(graph.endorse(two.x.key, k.id, k.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))), scheme).graph
        val failure = assertFailsWith<IllegalArgumentException> { two.y.adopt(k, endorsed) }
        assertAll(
            { assertTrue("last signed for ${own.persona.value}" in failure.message.orEmpty(), failure.message) },
            { assertTrue(endorsed.isValid(k.id), "the rig: k speaks for x's persona") },
            { assertNull(two.y.graph(endorsed.persona)) },
            { assertNull(two.yDurable.peek(), "nothing written") },
        )
    }

    @Test
    fun adoptOfAKeyBoundToAnotherPersonaThrowsAndTheStoreStillOpens() = runTest {
        // x holds personas A and B and endorses one y key, k, in both. k has signed nothing, so
        // only the binding says it is A's.
        val xStore = open()
        val a = xStore.mintOne(1)
        val b = xStore.mintOne(2)
        val yKeys = keysOver(InMemoryDeviceKeyStore.Medium())
        val yDurable = FlakyDurableStore()
        val y = PersonaStore.open(yDurable, yKeys, scheme)
        val k = yKeys.newPersonaKey()
        for (p in listOf(a, b)) {
            written(xStore.endorse(p.id, p.key, k.id, k.sealingKey, DeviceRank.Trusted))
        }
        val inA = y.adopt(k, xStore.graph(a.id) ?: fail("no graph"))
        val graphB = xStore.graph(b.id) ?: fail("no graph")
        val head = k.lastSigned()
        val storedBefore = yDurable.peek()
        val failure = assertFailsWith<IllegalArgumentException> { y.adopt(k, graphB) }
        val storedAfter = yDurable.peek()
        val reopened = PersonaStore.open(yDurable, yKeys, scheme)
        assertAll(
            { assertEquals(a.id, inA?.id, "the rig: k is A's") },
            { assertTrue(graphB.isValid(k.id), "the rig: k speaks for B too") },
            { assertNull(head, "the rig: k has no head to tell them apart") },
            { assertTrue("bound to ${a.id.value}" in failure.message.orEmpty(), failure.message) },
            { assertContentEquals(storedBefore, storedAfter, "nothing written") },
            { assertEquals(listOf(a.id), reopened.personas().map { it.id }, "the store still opens, with k in A alone") },
        )
    }

    @Test
    fun aFoundKeyThatSpeaksWhereTheCurrentOneNoLongerDoesBecomesCurrent() = runTest {
        val (p, k2) = currentKeyRevokedByAFoundKey()
        val reopened = open()
        val current = reopened.personas().single()
        val again = open().personas().single()
        assertAll(
            { assertFalse(reopened.graph(p.id)?.isValid(p.key.id) == true, "the rig: the old current key is revoked") },
            { assertEquals(k2.handle, current.key.handle, "the found key is current") },
            { assertEquals(2, current.generation) },
            { assertEquals(p.localDeviceId, current.localDeviceId) },
            { assertEquals(k2.handle, again.key.handle, "and kept") },
            { assertEquals(2, again.generation) },
        )
    }

    @Test
    fun aCurrentKeyThatCannotBeReadIsNotReplaced() = runTest {
        val (p, k2) = currentKeyRevokedByAFoundKey()
        val healthy = medium.snapshot()
        medium.damage(p.key.handle)
        val whileUnreadable = open()
        medium.restore(healthy)
        val afterwards = open()
        val pending = afterwards.pending()
        assertAll(
            { assertEquals(emptyList(), whileUnreadable.personas(), "the rig: the current key did not read back") },
            { assertTrue(whileUnreadable.graph(p.id)?.isValid(k2.id) == true, "the rig: the found key speaks") },
            { assertEquals(listOf(p.key.handle), afterwards.personas().map { it.key.handle }, "the current key is still current") },
            { assertEquals(1, afterwards.personas().single().generation) },
            { assertEquals(emptyList(), pending, "the found key is bound, as a former key") },
        )
    }

    @Test
    fun aHandleAlreadyBeingWorkedOnIsRefused() = runTest {
        val two = TwoDevices()
        val graph = two.xGraph()
        val gated = GatedRead(two.yKeys)
        val y = PersonaStore.open(two.yDurable, gated, scheme)
        val k = two.yKeys.newPersonaKey()
        val endorsed = graph.merge(listOf(written(graph.endorse(two.x.key, k.id, k.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))), scheme).graph
        gated.arm()
        val adopting = async { y.adopt(k, endorsed) }
        runCurrent()
        val refused = assertFailsWith<IllegalStateException> { y.reclaimPending(k.handle) }
        val listedWhileBusy = two.yKeys.personaKeyHandles()
        gated.release()
        val adopted = adopting.await()
        assertAll(
            { assertTrue(gated.waited, "the rig: adopt was inside its key-store read") },
            { assertTrue("already" in refused.message.orEmpty(), refused.message) },
            { assertEquals(listOf(k.handle), listedWhileBusy, "the key was not reclaimed") },
            { assertEquals(k.handle, adopted?.key?.handle, "and adopt finished") },
        )
    }

    @Test
    fun aChangeCancelledDuringItsWriteLeavesMemoryAndDiskAgreeing() = runTest {
        val orphaning = OrphaningWrite(this)
        val store = PersonaStore.open(orphaning, keys, scheme)
        val p = store.mintOne()
        val second = keys.newPersonaKey()
        val endorsement = written((store.graph(p.id) ?: fail("no graph")).endorse(p.key, second.id, second.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        orphaning.arm()
        val merging = launch { store.merge(p.id, listOf(endorsement)) }
        runCurrent()
        merging.cancel()
        runCurrent()
        val cancelledBeforeCommit = merging.isCancelled && orphaning.commits == 0
        orphaning.release()
        runCurrent()
        val inMemory = store.graph(p.id)?.isValid(second.id)
        val onDisk = PersonaStore.open(orphaning, keys, scheme).graph(p.id)?.isValid(second.id)
        assertAll(
            { assertTrue(cancelledBeforeCommit, "the rig: the caller was cancelled before the write committed") },
            { assertEquals(1, orphaning.commits, "the rig: the write committed after all") },
            { assertEquals(true, onDisk, "the rig: the disk has it") },
            { assertEquals(onDisk, inMemory, "memory agrees with the disk") },
        )
    }

    /**
     * A persona whose current key p.key endorsed k2, which the store recorded, and k2 then revoked
     * p.key, kept only as k2's head: what losing the store's last write leaves.
     */
    private suspend fun currentKeyRevokedByAFoundKey(): Pair<StoredPersona, PersonaDeviceKey> {
        val store = open()
        val p = store.mintOne()
        val k2 = keys.newPersonaKey()
        written(store.endorse(p.id, p.key, k2.id, k2.sealingKey, DeviceRank.Trusted))
        written((store.graph(p.id) ?: fail("no graph")).revoke(k2, p.key.id))
        return p to k2
    }

    /**
     * Two devices of one persona: X mints it, Y holds keys X endorses. Y's store and key store are
     * its own.
     */
    private inner class TwoDevices {
        val yKeys = keysOver(InMemoryDeviceKeyStore.Medium())
        val yDurable = FlakyDurableStore()
        lateinit var x: StoredPersona
        lateinit var xStore: PersonaStore
        lateinit var y: PersonaStore

        suspend fun xGraph(): PersonaGraph {
            if (!::x.isInitialized) {
                xStore = open()
                x = xStore.mintOne()
                y = PersonaStore.open(yDurable, yKeys, scheme)
            }
            return xStore.graph(x.id) ?: fail("no graph")
        }

        suspend fun adoptFirst(): StoredPersona {
            xGraph() // opens both stores and mints x on first use
            val y1 = yKeys.newPersonaKey()
            written(xStore.endorse(x.id, x.key, y1.id, y1.sealingKey, DeviceRank.Trusted))
            return y.adopt(y1, xGraph()) ?: fail("y1 not adopted")
        }

        suspend fun revokeAndAdoptAgain(): StoredPersona {
            val y1 = y.personas().single().key
            xStore.merge(x.id, listOf(written(xGraph().revoke(x.key, y1.id))))
            val y2 = yKeys.newPersonaKey()
            written(xStore.endorse(x.id, x.key, y2.id, y2.sealingKey, DeviceRank.Trusted))
            return y.adopt(y2, xGraph()) ?: fail("y2 not adopted")
        }
    }

    /** A durable store whose next write can be made to fail, changing nothing. */
    private class FlakyDurableStore : DurableStore {
        private val inner = InMemoryDurableStore()
        private var failNext = false
        private var latest: ByteArray? = null
        var failures = 0
            private set

        fun failNextWrite() {
            failNext = true
        }

        fun peek(): ByteArray? = latest?.copyOf()

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (failNext) {
                failNext = false
                failures++
                throw IllegalStateException("the test store refused a write")
            }
            inner.write(key, bytes)
            latest = bytes.copyOf()
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    /**
     * A retirement voids every pass the persona issued or holds (spec Decided 23), so merging one erases
     * them from the device's key store: the pass letting the persona back in, the pass a persona room
     * keeps (to the persona's key on this device), the pass to a sibling key the persona endorsed, and
     * the passes issued in its name or by its key. The device's own pass and another persona's, and its
     * key's, stay. The control is the same merge before the retirement, the endorsement, which leaves
     * every pass where it is.
     */
    @Test
    fun retirementPrunesPassesNamingThePersona() = runTest {
        val store = open()
        val retiring = store.mintOne(1)
        val other = store.mintOne(2)
        val sibling = scheme.generate().id
        val passes = keepPassesNaming(retiring, other, sibling)
        written(store.endorse(retiring.id, retiring.key, sibling, newSealingKey(), DeviceRank.Ordinary))
        val afterEndorsing = keys.grants().toSet()

        val retirement = written(assertNotNull(store.graph(retiring.id)).retire(retiring.key))
        store.merge(retiring.id, listOf(retirement))
        val afterRetiring = keys.grants().toSet()

        assertAll(
            { assertEquals(passes.all, afterEndorsing, "control: a merge that does not retire the persona leaves every pass") },
            { assertTrue(assertNotNull(store.graph(retiring.id)).isRetired, "rig: the persona is retired") },
            { assertEquals(passes.notNaming, afterRetiring, "the passes to and from the retired persona are gone, and only those") },
        )
    }

    /**
     * A merge erases a retired persona's passes after its own write, so a crash between the two leaves
     * them; the next [PersonaStore.open] erases them. The rig is a key store whose next
     * [DeviceKeyStore.forgetGrants] throws, standing in for the crash.
     */
    @Test
    fun openFinishesThePruneACrashCutShort() = runTest {
        val failing = FailsNextForgetGrants(keys)
        val store = open(keys = failing)
        val retiring = store.mintOne(1)
        val other = store.mintOne(2)
        val passes = keepPassesNaming(retiring, other)
        val retirement = written(assertNotNull(store.graph(retiring.id)).retire(retiring.key))
        failing.failNext = true
        val crash = try {
            store.merge(retiring.id, listOf(retirement))
            null
        } catch (e: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            e
        }
        val afterCrash = keys.grants().toSet()

        val reopened = open(keys = failing)
        val afterReopen = keys.grants().toSet()

        assertAll(
            { assertEquals(FailsNextForgetGrants.MESSAGE, crash?.message, "rig: the erase after the merge failed") },
            { assertEquals(passes.all, afterCrash, "rig: so every pass was still held") },
            { assertTrue(assertNotNull(reopened.graph(retiring.id)).isRetired, "rig: the retirement itself was kept") },
            { assertEquals(passes.notNaming, afterReopen, "the reopen erases the retired persona's passes, and only those") },
        )
    }

    /**
     * What a [PersonaStore.retire] whose erase throws does today, and what it loses. The retirement is
     * kept before the erase, so the call throws with no [RetirementOutcome.Retired] and its hosts to
     * tell; a second call is refused, since the persona is retired; and the next [PersonaStore.open]
     * erases the passes the hosts would be read from. Nothing on the device can name them again.
     * #4177 tracks keeping them; when it lands, this test changes with it.
     */
    @Test
    fun retireWhoseEraseThrowsLosesTheHostsToTell() = runTest {
        val failing = FailsNextForgetGrants(keys)
        val store = open(keys = failing)
        val retiring = store.mintOne(1)
        val other = store.mintOne(2)
        val passes = keepPassesNaming(retiring, other)
        failing.failNext = true
        val crash = try {
            store.retire(retiring.id, retiring.key)
            null
        } catch (e: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            e
        }
        val afterCrash = keys.grants().toSet()
        val retiredAfterCrash = assertNotNull(store.graph(retiring.id)).isRetired

        val again = store.retire(retiring.id, retiring.key)
        val reopened = open(keys = failing)
        val afterReopen = keys.grants().toSet()

        assertAll(
            { assertEquals(FailsNextForgetGrants.MESSAGE, crash?.message, "rig: the erase inside retire failed, so retire threw") },
            { assertEquals(passes.all, afterCrash, "rig: so every pass was still held") },
            { assertTrue(afterCrash.any { it.subject == GrantSubject.Persona(retiring.id) }, "rig: a host had let the persona in, so there was a host to tell") },
            { assertTrue(retiredAfterCrash, "the retirement was kept before the erase threw") },
            { assertIs<RetirementOutcome.Refused>(again, "a second retire is refused, so it cannot answer the hosts") },
            { assertTrue(assertNotNull(reopened.graph(retiring.id)).isRetired, "the reopen still holds the persona retired") },
            { assertEquals(passes.notNaming, afterReopen, "and erases its passes, the only record of the hosts") },
        )
    }

    /**
     * Passes in [keys] naming [persona], as subject and as issuer, by its id and by its keys (this
     * device's, and [sibling] when given), and three naming neither.
     */
    private class Passes(val all: Set<Grant>, val notNaming: Set<Grant>)

    private suspend fun keepPassesNaming(persona: StoredPersona, other: StoredPersona, sibling: DidKey? = null): Passes {
        val host = scheme.generate()
        val me = GrantSubject.Key(keys.deviceKey().id)
        suspend fun pass(authority: GrantAuthority, subject: GrantSubject, signer: DeviceKey = host) =
            Grant.issue(signer, authority, subject, GrantScope.AnyRoomOfIssuer, issuedAt = 1, notAfter = Grant.NO_EXPIRY)
        val naming = setOfNotNull(
            pass(GrantAuthority.Key(host.id), GrantSubject.Persona(persona.id)),
            pass(GrantAuthority.Key(host.id), GrantSubject.Key(persona.key.id)),
            pass(GrantAuthority.Persona(persona.id, host.id), me),
            pass(GrantAuthority.Key(persona.key.id), me, signer = persona.key),
            sibling?.let { pass(GrantAuthority.Key(host.id), GrantSubject.Key(it)) },
        )
        val notNaming = setOf(
            pass(GrantAuthority.Key(host.id), me),
            pass(GrantAuthority.Key(host.id), GrantSubject.Persona(other.id)),
            pass(GrantAuthority.Key(host.id), GrantSubject.Key(other.key.id)),
        )
        (naming + notNaming).forEach { keys.keepGrant(it) }
        check(keys.grants().toSet() == naming + notNaming) { "rig: every pass is held before the merge" }
        return Passes(naming + notNaming, notNaming)
    }

    private suspend fun newSealingKey(): PersonaSealingKey = PersonaSealingKey(scheme.generate().id.compressedPoint())

    /** A key store whose next [forgetGrants], once armed, throws before erasing anything. */
    private class FailsNextForgetGrants(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var failNext = false

        override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>) {
            if (failNext) {
                failNext = false
                throw IllegalStateException(MESSAGE)
            }
            inner.forgetGrants(persona, keys)
        }

        companion object {
            const val MESSAGE = "the key store failed to erase the passes"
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

    /**
     * A durable store whose armed write commits in [scope] once [release]d, whatever happens to the
     * caller meanwhile: a store that can commit after its caller stops waiting.
     */
    private class OrphaningWrite(private val scope: CoroutineScope) : DurableStore {
        private val inner = InMemoryDurableStore()
        private var gate: CompletableDeferred<Unit>? = null
        var commits = 0
            private set

        fun arm() {
            gate = CompletableDeferred()
        }

        fun release() {
            gate?.complete(Unit)
        }

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            val armed = gate ?: return inner.write(key, bytes)
            val commit = scope.async {
                armed.await()
                inner.write(key, bytes)
                commits++
            }
            commit.await()
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    /** A key store that lists nothing, as a degraded one can, and reads every key it holds. */
    private class ListingNothing(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        override suspend fun personaKeyHandles(): List<PersonaKeyHandle> = emptyList()
    }

    /**
     * A key store whose keys' [PersonaDeviceKey.signNext] commits and then throws, as a caller's
     * `withTimeout` landing after the write would.
     */
    private class ThrowingAfterCommit(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        val made = ArrayList<PersonaDeviceKey>()

        override suspend fun newPersonaKey(): PersonaDeviceKey {
            val key = inner.newPersonaKey()
            made += key
            return object : PersonaDeviceKey by key {
                override suspend fun signNext(
                    compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
                    wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
                ): SignedNext {
                    key.signNext(compose, wire)
                    throw IllegalStateException(MESSAGE)
                }
            }
        }

        companion object {
            const val MESSAGE = "thrown from outside the store, after the commit"
        }
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { at -> needle.indices.all { haystack[at + it] == needle[it] } }
}
