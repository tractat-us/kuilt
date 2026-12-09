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
import kotlin.test.assertIs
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
        val shared = method()
        val onlyA = method()
        val a = store.holdPasskeyPersona(keys, shared, listOf("a.example"), scheme, p256 = listOf(onlyA))
        // The mint records b's one method itself.
        val b = store.mint(Random(2), listOf(RecoveryKeySource { RecordedRecovery.P256(shared) }))
        store.recordRecovery(a.id, RecordedRecovery.Passkey(shared, "a.example", byteArrayOf(1, 2, 3)))
        store.recordRecovery(a.id, RecordedRecovery.P256(onlyA))
        val reopened = open()
        assertAll(
            { assertEquals(listOf(onlyA), store.recoveryMethodsServingOnly(a.id), "the shared method serves b too") },
            { assertEquals(emptyList(), store.recoveryMethodsServingOnly(b.id), "b's one method serves a too") },
            { assertEquals(listOf(onlyA), reopened.recoveryMethodsServingOnly(a.id), "the index survives a reopen") },
            {
                val kept = reopened.recoveryMethods(a.id).single { it.method == shared }
                assertContentEquals(byteArrayOf(1, 2, 3), assertIs<RecordedRecovery.Passkey>(kept).credentialId, "with its credential id")
            },
            { assertIs<RecordedRecovery.P256>(reopened.recoveryMethods(b.id).single(), "and a P-256 method where one was given") },
        )
    }

    @Test
    fun recordingAMethodAgainReplacesItsCredentialId() = runTest {
        val store = open()
        val m = method()
        val a = store.holdPasskeyPersona(keys, m, listOf("a.example"), scheme)
        store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "a.example", byteArrayOf(1)))
        store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "a.example", byteArrayOf(2)))
        val read = open().recoveryMethods(a.id)
        assertAll(
            { assertEquals(1, read.size) },
            { assertContentEquals(byteArrayOf(2), assertIs<RecordedRecovery.Passkey>(read.single()).credentialId) },
        )
    }

    @Test
    fun recordRecoveryRefusesAPersonaNotHeldAndABadCredentialId() = runTest {
        val store = open()
        val m = method()
        val a = store.holdPasskeyPersona(keys, m, listOf("a.example"), scheme)
        val stranger = PersonaStore.open(InMemoryDurableStore(), keysOver(), scheme).mint(Random(9)).id
        assertFailsWith<IllegalArgumentException>("a persona not held") { store.recordRecovery(stranger, RecordedRecovery.P256(m)) }
        assertFailsWith<IllegalArgumentException>("an empty credential id") { RecordedRecovery.Passkey(m, "a.example", ByteArray(0)) }
        assertFailsWith<IllegalArgumentException>("a credential id past 1023 bytes") { RecordedRecovery.Passkey(m, "a.example", ByteArray(1024)) }
        store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "a.example", ByteArray(1023)))
        assertAll(
            { assertEquals(listOf(m), store.recoveryMethods(a.id).map { it.method }, "control: 1023 bytes is kept") },
            { assertEquals(1023, assertIs<RecordedRecovery.Passkey>(store.recoveryMethods(a.id).single()).credentialId?.size) },
        )
    }

    /**
     * A passkey's rpId is kept with its method (#4105), across a reopen, and recording the method
     * again replaces it: what the writer's guard reads to refuse an endorsement of the passkey's key.
     */
    @Test
    fun aPasskeysRpIdIsKeptAndReplaced() = runTest {
        val store = open()
        val passkey = method()
        val p256 = method()
        val a = store.holdPasskeyPersona(keys, passkey, listOf("a.example", "b.example"), scheme, p256 = listOf(p256))
        store.recordRecovery(a.id, RecordedRecovery.Passkey(passkey, "a.example", byteArrayOf(1)))
        store.recordRecovery(a.id, RecordedRecovery.P256(p256))
        val reopened = open()
        store.recordRecovery(a.id, RecordedRecovery.Passkey(passkey, "b.example", byteArrayOf(1)))
        val replaced = open()
        assertAll(
            { assertEquals("a.example", reopened.recoveryMethods(a.id).single { it.method == passkey }.let { it as? RecordedRecovery.Passkey }?.rpId, "the rpId survives a reopen") },
            { assertNull(reopened.recoveryMethods(a.id).single { it.method == p256 }.let { it as? RecordedRecovery.Passkey }?.rpId, "a method with none keeps none") },
            { assertEquals("b.example", replaced.recoveryMethods(a.id).single { it.method == passkey }.let { it as? RecordedRecovery.Passkey }?.rpId, "recording again replaces it") },
        )
    }

    /** An rpId is what a passkey commitment covers ([CommittedKey]): 1 to 255 bytes of UTF-8. */
    @Test
    fun recordRecoveryRefusesABadRpId() = runTest {
        val store = open()
        val m = method()
        val a = store.holdPasskeyPersona(keys, m, listOf("a".repeat(255)), scheme)
        assertFailsWith<IllegalArgumentException>("an empty rpId") { store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "", null)) }
        assertFailsWith<IllegalArgumentException>("an rpId past 255 bytes") { store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "a".repeat(256), null)) }
        assertFailsWith<IllegalArgumentException>("an rpId that is not UTF-8") { store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "a\ud800b", null)) }
        val refusedLeavesNothing = store.recoveryMethods(a.id)
        store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "a".repeat(255), null))
        val kept = open().recoveryMethods(a.id)
        assertAll(
            { assertEquals(emptyList(), refusedLeavesNothing, "a refused record keeps nothing") },
            { assertEquals("a".repeat(255), (kept.single() as? RecordedRecovery.Passkey)?.rpId, "control: 255 bytes is kept") },
        )
    }

    @Test
    fun indexIsLocalAndNeverInAStatement() = runTest {
        val store = open()
        val m = method()
        val a = store.holdPasskeyPersona(keys, m, listOf("a.example"), scheme)
        val graphBefore = assertNotNull(store.graph(a.id))
        val headBefore = a.key.lastSigned()
        val signsBefore = keys.signs
        val credential = byteArrayOf(7, 7, 7, 7, 7, 7, 7, 7)
        store.recordRecovery(a.id, RecordedRecovery.Passkey(m, "a.example", credential))
        val graphAfter = assertNotNull(store.graph(a.id))
        val wires = graphAfter.statements.map { it.wire }
        val headAfter = a.key.lastSigned()
        assertAll(
            { assertEquals(listOf(m), store.recoveryMethods(a.id).map { it.method }, "rig: the method is recorded") },
            { assertEquals(graphBefore.statements.map { it.hash }, graphAfter.statements.map { it.hash }, "no statement was added") },
            { assertContentEquals(headBefore, headAfter, "the key signed nothing") },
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
        val recovery = method()
        val minted = x.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(recovery) }))
        val y = open()
        val y1 = keys.newPersonaKey()
        written(x.endorse(minted.id, minted.key, y1.id, y1.sealingKey, DeviceRank.Trusted))
        assertNotNull(y.adopt(y1, assertNotNull(x.graph(minted.id))))
        x.merge(minted.id, listOf(written(assertNotNull(x.graph(minted.id)).revoke(minted.key, y1.id))))
        val y2 = keys.newPersonaKey()
        written(x.endorse(minted.id, minted.key, y2.id, y2.sealingKey, DeviceRank.Trusted))
        val second = assertNotNull(y.adopt(y2, assertNotNull(x.graph(minted.id))))
        y.recordRecovery(minted.id, RecordedRecovery.P256(recovery))
        val other = y.mint(Random(2))
        val before = keys.personaKeyHandles().toSet()
        val host = scheme.generate()
        suspend fun pass(subject: GrantSubject) =
            Grant.issue(host, GrantAuthority.Key(host.id), subject, GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY)
        val naming = listOf(pass(GrantSubject.Persona(minted.id)), pass(GrantSubject.Key(y1.id)), pass(GrantSubject.Key(y2.id)))
        val notNaming = listOf(pass(GrantSubject.Persona(other.id)), pass(GrantSubject.Key(keys.deviceKey().id)))
        (naming + notNaming).forEach { keys.keepGrant(it) }
        val grantsBefore = keys.grants().toSet()

        y.forget(minted.id)

        val reopened = open()
        val bytes = durable.peek() ?: fail("nothing stored")
        val after = keys.personaKeyHandles()
        val grantsAfter = keys.grants().toSet()
        assertAll(
            { assertEquals((naming + notNaming).toSet(), grantsBefore, "rig: every pass was kept") },
            { assertEquals(notNaming.toSet(), grantsAfter, "the passes naming it or either key are gone, and only those") },
            { assertEquals(2, second.generation, "rig: two generations") },
            { assertEquals(setOf(y1.handle, y2.handle, other.key.handle), before, "rig: both generations' keys were kept") },
            { assertEquals(listOf(other.key.handle), after, "both keys and heads are gone, the other persona's stays") },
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
        // A persona with a recovery method, which the mint records, is retired by that method only.
        val recovery = scheme.generate()
        val p = store.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(recovery.id) }))
        val sibling = scheme.generate().id
        written(store.endorse(p.id, p.key, sibling, newSealingKey(), DeviceRank.Ordinary))
        val retirement = written(assertNotNull(store.graph(p.id)).retireAsRecovery(recovery.asStatementSigner()))
        store.merge(p.id, listOf(retirement))
        val indexBefore = store.recoveryMethods(p.id)

        store.forget(p.id)

        val reopened = open()
        val tombstone = assertNotNull(reopened.tombstone(p.id))
        val handles = keys.personaKeyHandles()
        assertAll(
            { assertTrue(tombstone.isRetired, "the tombstone is retired") },
            { assertTrue(tombstone.statements.any { it.hash == retirement.hash }, "and holds the retirement") },
            { assertTrue(assertNotNull(store.tombstone(p.id)).isRetired, "the store that forgot has it too") },
            { assertNull(reopened.graph(p.id), "the graph is gone") },
            { assertEquals(emptyList(), reopened.personas()) },
            { assertEquals(emptyList(), handles, "the key is gone") },
            { assertEquals(listOf<RecordedRecovery>(RecordedRecovery.P256(recovery.id)), indexBefore, "rig: the index held a method") },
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
        written(x.endorse(minted.id, minted.key, y1.id, y1.sealingKey, DeviceRank.Trusted))
        assertNotNull(y.adopt(y1, assertNotNull(x.graph(minted.id))))
        val xBefore = assertNotNull(x.graph(minted.id)).statements.map { it.hash }
        val grantsBefore = keys.grants()
        val signsBefore = keys.signs

        y.forget(minted.id)

        val grantsAfter = keys.grants()
        assertAll(
            { assertEquals(signsBefore, keys.signs, "no statement was signed") },
            { assertEquals(grantsBefore, grantsAfter, "no pass was kept") },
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
        written(store.endorse(p.id, p.key, stray.id, stray.sealingKey, DeviceRank.Trusted))
        written(assertNotNull(store.graph(p.id)).endorse(stray, scheme.generate().id, newSealingKey(), DeviceRank.Ordinary, recoveryIndex = emptyList()))
        val unrelated = keys.newPersonaKey()
        val pendingBefore = store.pending().toSet()

        store.forget(p.id)

        val after = keys.personaKeyHandles()
        assertAll(
            { assertEquals(setOf(stray.handle, unrelated.handle), pendingBefore, "rig: both were pending") },
            { assertEquals(listOf(unrelated.handle), after, "the key that signed for it is gone, the other stays") },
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
        val recovery = method()
        val p = store.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(recovery) }))
        val bytesBefore = durable.peek()
        durable.failNextWrite()

        assertFailsWith<IllegalStateException> { store.forget(p.id) }
        val afterFailure = Triple(store.personas().map { it.id }, keys.personaKeyHandles(), durable.peek())
        val reopenedBeforeRetry = open().recoveryMethods(p.id).size
        store.forget(p.id)
        val afterRetry = keys.personaKeyHandles()
        val reopenedAfterRetry = open().graph(p.id)

        assertAll(
            { assertEquals(1, durable.failures, "rig: the write failed") },
            { assertEquals(listOf(p.id), afterFailure.first, "the persona is still held") },
            { assertEquals(listOf(p.key.handle), afterFailure.second, "its key is still kept") },
            { assertContentEquals(bytesBefore, afterFailure.third, "the store is as it was") },
            { assertEquals(1, reopenedBeforeRetry, "a reopen before the retry still sees it whole") },
        )
        assertAll(
            { assertEquals(emptyList(), store.personas(), "the retry forgets it") },
            { assertEquals(emptyList(), afterRetry) },
            { assertNull(reopenedAfterRetry) },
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
        val afterReopen = keys.personaKeyHandles()
        val bytes = durable.peek() ?: fail("nothing stored")

        assertAll(
            { assertEquals(Rigged.MESSAGE, crash?.message, "rig: the erase failed midway") },
            { assertEquals(setOf(p.key.handle, other.key.handle), afterCrash.second, "rig: so the key was still kept") },
            { assertEquals(emptyList(), afterCrash.third, "rig: after its passes went") },
            { assertEquals(listOf(other.id), afterCrash.first, "the persona is already gone from the store that forgot") },
            { assertEquals(listOf(other.key.handle), afterReopen, "the reopen erases the key") },
            { assertEquals(listOf(other.id), reopened.personas().map { it.id }) },
            { assertNull(reopened.graph(p.id)) },
            { assertFalse(containsBytes(bytes, p.localDeviceId.encodeToByteArray()), "and the record") },
        )
    }

    // ── Forgetting everything ────────────────────────────────────────────────

    @Test
    fun forgetAllLeavesNothingNamingAnyPersona() = runTest {
        val store = open()
        val recovery = method()
        val a = store.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(recovery) }))
        val b = store.mint(Random(2))
        store.merge(b.id, listOf(written(assertNotNull(store.graph(b.id)).retire(b.key))))
        store.forget(b.id)
        durable.failNextWrite()
        runCatchingIse { store.mint(Random(3)) } // a persona whose key is pending
        val host = scheme.generate()
        keys.keepGrant(Grant.issue(host, GrantAuthority.Persona(a.id, host.id), GrantSubject.Key(keys.deviceKey().id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY))
        val before = Triple(store.tombstone(b.id), store.pending().size, keys.grants().size)

        store.forgetAll()

        val stored = durable.read(PersonaStore.DEFAULT_STORE_KEY)
        val handles = keys.personaKeyHandles()
        val grants = keys.grants()
        val reopened = open()
        val pending = reopened.pending()
        assertAll(
            { assertNotNull(before.first, "rig: a tombstone was kept") },
            { assertEquals(1, before.second, "rig: a key was pending") },
            { assertEquals(1, before.third, "rig: a pass issued in a persona's name was kept") },
            { assertNull(stored, "the durable store holds no entry") },
            { assertEquals(emptyList(), handles, "nor the key store a persona key") },
            { assertEquals(emptyList(), grants, "nor a pass") },
            { assertNull(medium.key, "nor the device key") },
            { assertEquals(emptyList(), store.personas()) },
            { assertNull(store.tombstone(b.id)) },
            { assertEquals(emptyList(), store.recoveryMethods(a.id)) },
            { assertEquals(emptyList(), reopened.personas()) },
            { assertNull(reopened.tombstone(b.id)) },
            { assertEquals(emptyList(), pending) },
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
        val handles = keys.personaKeyHandles()
        val stored = durable.read(PersonaStore.DEFAULT_STORE_KEY)
        assertAll(
            { assertEquals(Rigged.MESSAGE, crash?.message, "rig: the key store's forget failed") },
            { assertEquals(listOf(a.key.handle), afterCrash.first, "rig: so the key was still kept") },
            { assertFalse(containsBytes(afterCrash.second ?: fail("nothing stored"), a.localDeviceId.encodeToByteArray()), "the mark names no persona") },
            { assertTrue("forgetAll" in afterCrash.third?.message.orEmpty(), "and every other change refuses while it stands") },
            { assertEquals(emptyList(), handles, "the reopen erases the key") },
            { assertNull(stored, "and the store") },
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

        val handles = keys.personaKeyHandles()
        val bytesAfter = durable.peek()
        assertAll(
            { assertEquals(1, durable.failures, "rig: the write failed") },
            { assertEquals(listOf(a.id), store.personas().map { it.id }) },
            { assertEquals(listOf(a.key.handle), handles) },
            { assertContentEquals(bytesBefore, bytesAfter) },
        )
    }

    // ── Forgetting everything but a kept persona ─────────────────────────────

    /**
     * [PersonaStore.forgetAll] keeping one persona (#4309): the device key is new, the kept persona's
     * graph, key and passes stay and it signs after the new key is made, and every other persona key,
     * pass and record goes. The passes cover the edge the ruling names: one naming the kept persona and
     * the old device key goes. A kept id this store does not hold is ignored.
     */
    @Test
    fun forgetAllKeepingAPersonaKeepsItAndErasesTheRest() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        durable.failNextWrite()
        runCatchingIse { store.mint(Random(3)) } // a persona whose key is pending
        val stranger = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { newSealingKey() }, scheme).mint(Random(4))
        val device = keys.deviceKey().id
        val host = scheme.generate()
        suspend fun pass(authority: GrantAuthority, subject: GrantSubject) =
            Grant.issue(host, authority, subject, GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY).also { keys.keepGrant(it) }
        val toA = pass(GrantAuthority.Key(host.id), GrantSubject.Persona(a.id))
        val toAsKey = pass(GrantAuthority.Key(host.id), GrantSubject.Key(a.key.id))
        pass(GrantAuthority.Persona(a.id, host.id), GrantSubject.Key(device)) // names a and the device key
        pass(GrantAuthority.Key(host.id), GrantSubject.Persona(b.id))
        pass(GrantAuthority.Key(host.id), GrantSubject.Key(device))
        val before = Triple(keys.grants().size, keys.personaKeyHandles().size, store.pending().size)

        store.forgetAll(keep = setOf(a.id, stranger.id))

        val grants = keys.grants().toSet()
        val handles = keys.personaKeyHandles()
        val deviceErased = medium.key == null
        val newDevice = keys.deviceKey().id
        val reopened = open()
        val kept = reopened.personas().single()
        val signed = written(assertNotNull(reopened.graph(a.id)).retire(kept.key))
        val bytes = durable.peek() ?: fail("nothing stored")
        val pendingAfter = reopened.pending()
        assertAll(
            { assertEquals(Triple(5, 3, 1), before, "rig: five passes, three keys and a pending one were held") },
            { assertEquals(setOf(toA, toAsKey), grants, "only the kept persona's passes stay, and not one naming the old device key") },
            { assertEquals(listOf(a.key.handle), handles, "only the kept persona's key stays") },
            { assertTrue(deviceErased, "the device key is erased") },
            { assertTrue(newDevice != device, "and the next one is new") },
            { assertEquals(listOf(a.id), store.personas().map { it.id }, "the kept persona is still held") },
            { assertEquals(a.localDeviceId, kept.localDeviceId, "and after a reopen, as it was") },
            { assertEquals(a.key.handle, kept.key.handle) },
            { assertEquals(2L, assertIs<CausalFields.Device>(signed.causal).dot.seq, "it signs its next statement after the new device key is made") },
            { assertNull(store.graph(b.id), "the other persona is gone") },
            { assertNull(reopened.graph(b.id)) },
            { assertEquals(emptyList(), pendingAfter, "and so is the pending key") },
            { assertFalse(containsBytes(bytes, b.localDeviceId.encodeToByteArray()), "no byte here names the other persona") },
        )
    }

    /**
     * A [PersonaStore.forgetAll] keeping a persona that a crash cuts short is finished by the next
     * [PersonaStore.open], keeping what the mark kept, at either cut: before the key store's forget, and
     * after it and before the mark is lifted. The mark names only the kept persona.
     */
    @Test
    fun aForgetAllKeepingAPersonaCutBeforeTheKeyStoresForgetIsFinishedByTheNextOpen() = runTest {
        cutShortAndReopen("before the key store's forget")
    }

    /** As [aForgetAllKeepingAPersonaCutBeforeTheKeyStoresForgetIsFinishedByTheNextOpen], cut after it. */
    @Test
    fun aForgetAllKeepingAPersonaCutAfterTheKeyStoresForgetIsFinishedByTheNextOpen() = runTest {
        cutShortAndReopen("after the key store's forget")
    }

    private suspend fun cutShortAndReopen(cut: String) {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        val host = scheme.generate()
        val toA = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(a.id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY)
        keys.keepGrant(toA)
        keys.keepGrant(Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(b.id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY))
        val device = keys.deviceKey().id
        if (cut.startsWith("before")) keys.failNextForget = true else keys.afterForget = { durable.failNextWrite() }

        val crash = runCatchingIse { store.forgetAll(keep = setOf(a.id)) }
        val mark = durable.peek() ?: fail("nothing stored")
        val refused = runCatchingIse { store.mint(Random(3)) }

        val reopened = open()
        val handles = keys.personaKeyHandles()
        val grants = keys.grants()
        val newDevice = keys.deviceKey().id
        val signed = written(assertNotNull(reopened.graph(a.id)).retire(reopened.personas().single().key))
        val reopenedAgain = open().personas().map { it.id }
        assertAll(
            { assertNotNull(crash, "rig: the wipe was cut short $cut") },
            { assertTrue(containsBytes(mark, a.localDeviceId.encodeToByteArray()), "$cut: the mark holds the kept persona") },
            { assertFalse(containsBytes(mark, b.localDeviceId.encodeToByteArray()), "$cut: and names no other") },
            { assertTrue("forgetAll" in refused?.message.orEmpty(), "$cut: every other change refuses while it stands") },
            { assertEquals(listOf(a.key.handle), handles, "$cut: the reopen erases every other key") },
            { assertEquals(listOf(toA), grants, "$cut: and every other pass") },
            { assertTrue(newDevice != device, "$cut: and the device key") },
            { assertEquals(listOf(a.id), reopened.personas().map { it.id }, "$cut: keeping the persona the mark kept") },
            { assertEquals(listOf(a.localDeviceId), reopened.personas().map { it.localDeviceId }, "$cut: its record as it was, not rebound from its key") },
            { assertEquals(2L, assertIs<CausalFields.Device>(signed.causal).dot.seq, "$cut: which signs on") },
            { assertEquals(listOf(a.id), reopenedAgain, "$cut: and the mark is lifted for good") },
        )
    }

    /**
     * A [PersonaStore.forgetAll] keeping a persona that the key store refuses is never narrowed (#4309
     * review): the app that obeys the refusal and calls `forgetAll()` is refused too, and so is one
     * keeping another persona, so the kept persona's graph, key and pass survive every refusal. Each
     * refusal names the persona the mark keeps. Then calling it again with the same keep finishes it.
     */
    @Test
    fun aWipeCutShortRefusesAnotherKeepAndCallingItAgainWithTheSameKeepFinishesIt() = runTest {
        cutShortRefusedThenFinished(byReopening = false)
    }

    /** As [aWipeCutShortRefusesAnotherKeepAndCallingItAgainWithTheSameKeepFinishesIt], finished by a reopen alone. */
    @Test
    fun aWipeCutShortRefusesAnotherKeepAndAReopenFinishesIt() = runTest {
        cutShortRefusedThenFinished(byReopening = true)
    }

    private suspend fun cutShortRefusedThenFinished(byReopening: Boolean) {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        val host = scheme.generate()
        val toA = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(a.id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY)
        keys.keepGrant(toA)
        keys.keepGrant(Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(b.id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY))
        keys.failNextForget = true
        val crash = runCatchingIse { store.forgetAll(keep = setOf(a.id)) }
        val mark = durable.peek() ?: fail("nothing stored")

        val keepingNothing = runCatchingIse { store.forgetAll() }
        val keepingB = runCatchingIse { store.forgetAll(keep = setOf(b.id)) }
        val minting = runCatchingIse { store.mint(Random(3)) }
        val clearing = runCatchingIse { store.forgetPersonas() }
        val handlesAfterRefusals = keys.personaKeyHandles()
        val grantsAfterRefusals = keys.grants()
        val markAfterRefusals = durable.peek() ?: fail("nothing stored")
        val graphAfterRefusals = store.graph(a.id)

        val finished = if (byReopening) open() else store.also { it.forgetAll(keep = setOf(a.id)) }
        val how = if (byReopening) "a reopen" else "forgetAll with the same keep"
        val finishes = "forgetAll(keep = {${a.id.value}})"
        val held = finished.personas().map { it.id }
        val handles = keys.personaKeyHandles()
        val grants = keys.grants()
        val reopened = open().personas().map { it.id }
        assertAll(
            { assertNotNull(crash, "rig: the wipe was cut short") },
            { assertTrue(finishes in keepingNothing?.message.orEmpty(), "forgetAll() is refused, naming the kept persona: $keepingNothing") },
            { assertTrue(finishes in keepingB?.message.orEmpty(), "forgetAll keeping another persona is refused: $keepingB") },
            { assertTrue(finishes in minting?.message.orEmpty(), "a mint is refused, naming how to finish: $minting") },
            { assertTrue(finishes in clearing?.message.orEmpty(), "forgetPersonas is refused, naming how to finish: $clearing") },
            { assertTrue(a.key.handle in handlesAfterRefusals, "the kept persona's key survives every refusal") },
            { assertTrue(toA in grantsAfterRefusals, "and its pass") },
            { assertContentEquals(mark, markAfterRefusals, "and the mark is as it was") },
            { assertNotNull(graphAfterRefusals, "and its graph") },
            { assertEquals(listOf(a.id), held, "$how finishes the wipe, keeping the persona") },
            { assertEquals(listOf(a.key.handle), handles, "$how erases every other key") },
            { assertEquals(listOf(toA), grants, "$how erases every other pass") },
            { assertEquals(listOf(a.id), reopened, "$how lifts the mark") },
        )
    }

    // ── Forgetting every persona, keeping the device ─────────────────────────

    /**
     * Every persona goes, a pending mint's key included, with every pass naming a persona; the device
     * key and the pass a key host gave the device itself stay, and no byte here names a persona.
     */
    @Test
    fun forgetPersonasKeepsTheDeviceAndItsKeyHostPass() = runTest {
        val store = open()
        val recovery = method()
        val a = store.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(recovery) }))
        val b = store.mint(Random(2))
        durable.failNextWrite()
        runCatchingIse { store.mint(Random(3)) }
        val pendingHandle = store.pending().single()
        val pendingPersona = assertNotNull(PersonaStatement.decode(assertNotNull(keys.personaKey(pendingHandle)?.lastSigned())) as? Inception).persona
        val device = keys.deviceKey().id
        val host = scheme.generate()
        suspend fun pass(authority: GrantAuthority, subject: GrantSubject) =
            Grant.issue(host, authority, subject, GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY)
        val devicePass = pass(GrantAuthority.Key(host.id), GrantSubject.Key(device))
        val naming = listOf(
            pass(GrantAuthority.Key(host.id), GrantSubject.Persona(a.id)),
            pass(GrantAuthority.Key(host.id), GrantSubject.Key(b.key.id)),
            pass(GrantAuthority.Persona(b.id, host.id), GrantSubject.Key(device)),
            pass(GrantAuthority.Key(host.id), GrantSubject.Persona(pendingPersona)),
        )
        (naming + devicePass).forEach { keys.keepGrant(it) }
        val grantsBefore = keys.grants().toSet()
        val needles = listOf(a, b).flatMap { p ->
            listOf(p.localDeviceId.encodeToByteArray(), p.key.handle.value.encodeToByteArray(), inceptionHash(store, p.id))
        }

        store.forgetPersonas()

        val bytes = durable.peek() ?: fail("nothing stored")
        val handles = keys.personaKeyHandles()
        val grants = keys.grants().toSet()
        val deviceAfter = keys.deviceKey().id
        val reopened = open()
        val minted = runCatchingIse { store.mint(Random(4)) }
        assertAll(
            { assertEquals((naming + devicePass).toSet(), grantsBefore, "rig: every pass was kept") },
            { assertEquals(device, deviceAfter, "the device key stays") },
            { assertEquals(setOf(devicePass), grants, "the key host's pass to the device stays, and only it") },
            { assertEquals(emptyList(), handles, "every persona key goes, the pending mint's included") },
            { assertTrue(needles.none { containsBytes(bytes, it) }, "no byte here names a persona") },
            { assertEquals(emptyList(), reopened.personas()) },
            { assertEquals(emptyList(), reopened.recoveryMethods(a.id)) },
            { assertNull(minted, "the mark is lifted: a new persona can be minted") },
        )
    }

    @Test
    fun forgetPersonasKeepsARetiredPersonasTombstone() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        store.merge(p.id, listOf(written(assertNotNull(store.graph(p.id)).retire(p.key))))
        store.mint(Random(2))

        store.forgetPersonas()

        val reopened = open()
        assertAll(
            { assertTrue(assertNotNull(reopened.tombstone(p.id)).isRetired, "the retired persona leaves its tombstone") },
            { assertEquals(emptyList(), reopened.personas()) },
        )
    }

    @Test
    fun aFailedForgetPersonasWriteChangesNothingAndARetryRedoesIt() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val bytesBefore = durable.peek()
        durable.failNextWrite()

        assertFailsWith<IllegalStateException> { store.forgetPersonas() }
        val afterFailure = Triple(store.personas().map { it.id }, keys.personaKeyHandles(), durable.peek())
        store.forgetPersonas()
        val afterRetry = keys.personaKeyHandles()

        assertAll(
            { assertEquals(1, durable.failures, "rig: the write failed") },
            { assertEquals(listOf(a.id), afterFailure.first, "the persona is still held") },
            { assertEquals(listOf(a.key.handle), afterFailure.second, "its key is still kept") },
            { assertContentEquals(bytesBefore, afterFailure.third, "the store is as it was") },
            { assertEquals(emptyList(), store.personas(), "the retry forgets it") },
            { assertEquals(emptyList(), afterRetry) },
        )
    }

    @Test
    fun aForgetPersonasCutShortIsFinishedByTheNextOpen() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        keys.failNextForgetPersonaKey = true

        val crash = runCatchingIse { store.forgetPersonas() }
        val afterCrash = keys.personaKeyHandles().toSet()
        val refused = runCatchingIse { store.recordRecovery(b.id, RecordedRecovery.P256(method())) }
        val listed = store.personas()

        val reopened = open()
        val afterReopen = keys.personaKeyHandles()
        val minted = runCatchingIse { reopened.mint(Random(3)) }
        assertAll(
            { assertEquals(Rigged.MESSAGE, crash?.message, "rig: an erase failed midway") },
            { assertTrue(afterCrash.isNotEmpty() && afterCrash.all { it in setOf(a.key.handle, b.key.handle) }, "rig: so a key was still kept") },
            { assertTrue("forgetPersonas" in refused?.message.orEmpty(), "every other change refuses while the mark stands: $refused") },
            { assertEquals(emptyList(), listed, "and no persona is listed") },
            { assertEquals(emptyList(), afterReopen, "the reopen erases every persona key left") },
            { assertNull(minted, "the reopen lifts the mark") },
        )
    }

    // ── What a forget races, and a forget that cannot finish ─────────────────

    /** An adopt that lands between the mark and the erase is refused, rather than bound to a persona being erased. */
    @Test
    fun anAdoptWhileAForgetIsUnderWayIsRefused() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val k = keys.newPersonaKey()
        written(store.endorse(p.id, p.key, k.id, k.sealingKey, DeviceRank.Trusted))
        val graph = assertNotNull(store.graph(p.id))
        var adopted: Result<StoredPersona?>? = null
        keys.beforeForgetGrants = {
            adopted = try {
                Result.success(store.adopt(k, graph))
            } catch (failure: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                Result.failure(failure)
            }
        }

        store.forget(p.id)

        val refusal = adopted?.exceptionOrNull()
        val reopened = open()
        assertAll(
            { assertNotNull(adopted, "rig: the adopt ran inside the forget") },
            { assertTrue("being forgotten" in refusal?.message.orEmpty(), "the adopt is refused: $adopted") },
            { assertEquals(emptyList(), store.personas()) },
            { assertEquals(emptyList(), reopened.personas(), "nothing is bound to the forgotten persona") },
        )
    }

    /**
     * A forget wins over an adopt under way (#4085). The adopt has read its key, an unbound one whose
     * last statement is about the persona, when the forget runs: the forget erases the key and the pass
     * to it, and the adopt, refused because a forget ran meanwhile, binds nothing.
     */
    @Test
    fun aForgetWinsOverAnAdoptUnderWay() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val k = keys.newPersonaKey()
        written(store.endorse(p.id, p.key, k.id, k.sealingKey, DeviceRank.Trusted))
        written(assertNotNull(store.graph(p.id)).endorse(k, scheme.generate().id, newSealingKey(), DeviceRank.Ordinary, recoveryIndex = emptyList()))
        val graph = assertNotNull(store.graph(p.id))
        val host = scheme.generate()
        keys.keepGrant(Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Key(k.id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY))
        var forgotten = false
        keys.afterRead = k.handle to {
            store.forget(p.id)
            forgotten = true
        }

        val refused = runCatchingIse { store.adopt(k, graph) }

        val handles = keys.personaKeyHandles()
        val grants = keys.grants()
        val reopened = open()
        assertAll(
            { assertTrue(forgotten, "rig: the forget ran after the adopt read its key") },
            { assertTrue("a forget ran while this adopt was under way" in refused?.message.orEmpty(), "the adopt is refused: $refused") },
            { assertEquals(emptyList(), handles, "the forget erased the key the adopt was working on") },
            { assertEquals(emptyList(), grants, "and the pass to it") },
            { assertEquals(emptyList(), store.personas(), "the adopt bound nothing") },
            { assertEquals(emptyList(), reopened.personas(), "nor does a reopen find anything") },
        )
    }

    /** A pass issued to a key that signed for the persona, but that its graph never held, goes too. */
    @Test
    fun forgetErasesAPassToAKeyTheGraphNeverHeld() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val stray = keys.newPersonaKey()
        // Endorsed in a copy only, so the store's graph never holds it; then it signs for the persona.
        val copy = assertNotNull(store.graph(p.id)).let { g ->
            g.merge(listOf(written(g.endorse(p.key, stray.id, stray.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))), scheme).graph
        }
        written(copy.endorse(stray, scheme.generate().id, newSealingKey(), DeviceRank.Ordinary, recoveryIndex = emptyList()))
        val host = scheme.generate()
        val pass = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Key(stray.id), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY)
        keys.keepGrant(pass)
        val heldBefore = assertNotNull(store.graph(p.id)).statements.any { (it as? Endorsement)?.key == stray.id }

        store.forget(p.id)

        val handles = keys.personaKeyHandles()
        val grants = keys.grants()
        assertAll(
            { assertFalse(heldBefore, "rig: the graph never held the key") },
            { assertEquals(emptyList(), handles, "rig: the key is erased") },
            { assertEquals(emptyList(), grants, "and so is the pass issued to it") },
        )
    }

    /**
     * Of two racing forgetAll calls, the second refuses a mint that runs after the first finished and
     * before it lifts its own mark (#4117), finishes without throwing, and leaves alone a persona
     * minted after it returns.
     */
    @Test
    fun aForgetAllThatFindsTheWipeFinishedKeepsWhatCameAfter() = runTest {
        val store = open()
        store.mint(Random(1))
        var refused: IllegalStateException? = null
        var innerFinished = false
        keys.afterForget = {
            store.forgetAll()
            innerFinished = true
            refused = runCatchingIse { store.mint(Random(2)) }
        }

        store.forgetAll()
        val minted = store.mint(Random(3))

        // Read the store, not a reopen: a reopen re-binds the minted key from its inception, hiding a lost record.
        val decoded = durable.peek()?.let { PersonaStoreLayout.decode(it) }
        assertAll(
            { assertTrue(innerFinished, "rig: the inner wipe finished inside the outer one") },
            { assertTrue("a forget ran while this mint was under way" in refused?.message.orEmpty(), "the mint inside is refused: $refused") },
            { assertEquals(listOf(minted.id), store.personas().map { it.id }, "a persona minted after both is held") },
            { assertEquals<List<PersonaId?>?>(listOf(minted.id), decoded?.records?.map { it.persona }, "and recorded") },
        )
    }

    /**
     * A forget the key store refuses at open (a locked iPhone's Keychain) keeps its mark: open succeeds,
     * every other persona is reachable, and the next open finishes it.
     */
    @Test
    fun aForgetTheKeyStoreRefusesAtOpenHidesOnlyItsPersona() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val otherRecovery = method()
        // Adopted, so its index starts empty and recording its method below is a real write.
        val other = store.holdPasskeyPersona(keys, otherRecovery, rpIds = emptyList(), scheme, p256 = listOf(otherRecovery))
        keys.failNextForgetPersonaKey = true
        val crash = runCatchingIse { store.forget(p.id) }
        keys.failNextForgetPersonaKey = true

        val first = open()
        val firstPersonas = first.personas().map { it.id }
        val stillKept = keys.personaKeyHandles().toSet()
        first.recordRecovery(other.id, RecordedRecovery.P256(otherRecovery))
        val second = open()
        val after = keys.personaKeyHandles()

        assertAll(
            { assertEquals(Rigged.MESSAGE, crash?.message, "rig: the forget was cut short") },
            { assertFalse(keys.failNextForgetPersonaKey, "rig: the open's erase was refused") },
            { assertEquals(setOf(p.key.handle, other.key.handle), stillKept, "rig: so the key was still kept") },
            { assertEquals(listOf(other.id), firstPersonas, "the open succeeds, with only the other persona") },
            { assertEquals(1, second.recoveryMethods(other.id).size, "the other persona can be written") },
            { assertEquals(listOf(other.key.handle), after, "the next open finishes the forget") },
            { assertEquals(listOf(other.id), second.personas().map { it.id }) },
        )
    }

    /** The same for a forgetPersonas: the store opens with its mark kept, and the next open finishes it. */
    @Test
    fun aForgetPersonasTheKeyStoreRefusesAtOpenIsFinishedLater() = runTest {
        val store = open()
        store.mint(Random(1))
        keys.failNextForgetPersonaKey = true
        val crash = runCatchingIse { store.forgetPersonas() }
        keys.failNextForgetPersonaKey = true

        val first = open()
        val stillKept = keys.personaKeyHandles()
        val refused = runCatchingIse { first.mint(Random(2)) }
        val second = open()
        val minted = runCatchingIse { second.mint(Random(3)) }

        assertAll(
            { assertEquals(Rigged.MESSAGE, crash?.message, "rig: the forgetPersonas was cut short") },
            { assertFalse(keys.failNextForgetPersonaKey, "rig: the open's erase was refused") },
            { assertEquals(1, stillKept.size, "rig: so the key was still kept") },
            { assertEquals(emptyList(), first.personas(), "the open succeeds, with the mark kept") },
            { assertTrue("forgetPersonas" in refused?.message.orEmpty(), "and the mark still refuses changes: $refused") },
            { assertNull(minted, "the next open finishes it and lifts the mark") },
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
        val pending = reopened.pending()
        val boundAtOpen = reopened.graph(p.id)
        val adopted = reopened.adopt(restoredKey, beforeRetirement)
        assertAll(
            { assertTrue(assertNotNull(reopened.tombstone(p.id)).isRetired, "rig: the tombstone is kept") },
            { assertEquals(p.key.id, restoredKey.id, "rig: the restored key is the persona's own") },
            { assertEquals(listOf(restored), pending, "the key stays pending") },
            { assertNull(boundAtOpen, "and binds to nothing at the open") },
            { assertNull(adopted, "nor can a graph from before the retirement adopt it") },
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
        val rewritten = assertNotNull(old.read(PersonaStore.DEFAULT_STORE_KEY))
        assertAll(
            { assertEquals(listOf(p.id), reopened.personas().map { it.id }) },
            { assertEquals(p.localDeviceId, reopened.personas().single().localDeviceId) },
            { assertEquals(emptyList(), reopened.recoveryMethods(p.id)) },
            { assertEquals(5.toByte(), rewritten[3], "written back as version 5") },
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

        /** Runs once, after the next read of its handle and before that read returns, and is cleared before it runs. */
        var afterRead: Pair<PersonaKeyHandle, suspend () -> Unit>? = null

        /** Runs once, before the next [forgetGrants], and is cleared before it runs. */
        var beforeForgetGrants: (suspend () -> Unit)? = null

        /** Runs once, after the next [forget] erased, and is cleared before it runs. */
        var afterForget: (suspend () -> Unit)? = null

        override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? {
            val read = inner.personaKey(handle)?.let(::counting)
            afterRead?.takeIf { it.first == handle }?.let { (_, hook) ->
                afterRead = null
                hook()
            }
            return read
        }

        override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>) {
            beforeForgetGrants?.let { hook ->
                beforeForgetGrants = null
                hook()
            }
            inner.forgetGrants(persona, keys)
        }

        override suspend fun forgetPersonaKey(handle: PersonaKeyHandle) {
            if (failNextForgetPersonaKey) {
                failNextForgetPersonaKey = false
                throw IllegalStateException(MESSAGE)
            }
            inner.forgetPersonaKey(handle)
        }

        override suspend fun forget(keep: Set<KeptPersona>) {
            if (failNextForget) {
                failNextForget = false
                throw IllegalStateException(MESSAGE)
            }
            inner.forget(keep)
            afterForget?.let { hook ->
                afterForget = null
                hook()
            }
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
