package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A host's revocations kept in a [DurableStore], so a restart does not let a revoked device back in on
 * its old pass. Every "after a restart" here is a second [RevocationList.open] on the same store: the
 * first list is never read again, so nothing it holds in memory can stand in for what reached the
 * store.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
class RevocationListPersistenceTest {
    @Test
    fun revocationSurvivesReopen() = runTest {
        val store = InMemoryDurableStore()
        val list = RevocationList.open(store)
        list.revoke(PHONE, notBefore = 1_000)
        list.revoke(LAPTOP, notBefore = 3_000)

        val restarted = RevocationList.open(store)
        assertAll(
            { assertEquals(1_000L, restarted.notBefore(PHONE)) },
            { assertEquals(3_000L, restarted.notBefore(LAPTOP)) },
            { assertNull(restarted.notBefore(TABLET), "a subject never revoked stays unrevoked") },
        )
    }

    @Test
    fun theKeyIsTheCallersChoice() = runTest {
        // Two lists in one store under different keys are two lists.
        val store = InMemoryDurableStore()
        RevocationList.open(store, StoreKey("room-a.revocations")).revoke(PHONE, notBefore = 1_000)

        val sameKey = RevocationList.open(store, StoreKey("room-a.revocations"))
        val otherKey = RevocationList.open(store, StoreKey("room-b.revocations"))
        val defaultKey = RevocationList.open(store)
        assertAll(
            { assertEquals(1_000L, sameKey.notBefore(PHONE)) },
            { assertNull(otherKey.notBefore(PHONE)) },
            { assertNull(defaultKey.notBefore(PHONE)) },
        )
    }

    @Test
    fun aLostStoreForgetsEveryRevocation() = runTest {
        // The spec's first failure mode, and the dangerous direction: a store that comes back empty
        // is indistinguishable from a host that never revoked anyone, so a revoked device returns on
        // its old pass. Pinned so it stays a documented property rather than a surprise.
        val store = InMemoryDurableStore()
        RevocationList.open(store).revoke(PHONE, notBefore = 1_000)
        val before = RevocationList.open(store).notBefore(PHONE)
        store.delete(RevocationList.DEFAULT_STORE_KEY)

        val afterLoss = RevocationList.open(store)
        assertAll(
            { assertEquals(1_000L, before, "the revocation was in the store before it was lost") },
            { assertNull(afterLoss.notBefore(PHONE), "a lost store opens as an empty list") },
        )
    }

    @Test
    fun aLostHostKeyIsTheSafeDirection() = runTest {
        // The spec's second failure mode. The revocations survive, but the host's key does not: every
        // pass it issued is now from an issuer it does not trust, so the device is vetted again.
        val store = InMemoryDurableStore()
        val oldHost = DeviceKey.generate()
        val phone = DeviceKey.generate()
        val pass = Grant.issue(oldHost, phone.id, GrantScope.AnyRoomOfIssuer, issuedAt = 1_000, notAfter = Grant.NO_EXPIRY)
        RevocationList.open(store).revoke(phone.id, notBefore = 500)

        val newHost = DeviceKey.generate()
        val restarted = RevocationList.open(store)
        val verdict = GrantTrust(newHost.id, restarted).verify(pass, phone.id, "table-7", now = 2_000)
        assertAll(
            { assertEquals(500L, restarted.notBefore(phone.id), "the revocations came back") },
            { assertEquals(GrantVerdict.UntrustedIssuer, verdict) },
        )
    }

    @Test
    fun corruptStoredListFailsLoudly() = runTest {
        // Opening a damaged list as empty would forget every revocation without a word, which is the
        // dangerous direction; so it refuses, names the key, and leaves the bytes for a person to see.
        val key = StoreKey("host-7.revocations")
        val entry = POINT + CUTOFF_BYTES
        val corrupt = mapOf(
            "empty" to byteArrayOf(),
            "foreign" to "not a revocation list".encodeToByteArray(),
            "unknown version" to MAGIC + byteArrayOf(0x03) + entry,
            "v2 truncated entry" to V2_HEADER + V2_KEY_ENTRY.copyOf(V2_KEY_ENTRY.size - 1),
            "v2 truncated length" to V2_HEADER + byteArrayOf(0x01, 0x00),
            "v2 key of the wrong size" to V2_HEADER + byteArrayOf(0x01, 0x00, 0x20) + POINT.copyOf(32) + CUTOFF_BYTES,
            "v2 persona of the wrong size" to V2_HEADER + byteArrayOf(0x02, 0x00, 0x21) + PERSONA_HASH + byteArrayOf(0x00) + CUTOFF_BYTES,
            "v2 uncompressed lead byte" to V2_HEADER + byteArrayOf(0x01, 0x00, 0x21, 0x04) + POINT.copyOfRange(1, POINT.size) + CUTOFF_BYTES,
            "v2 one subject twice" to V2_HEADER + V2_PERSONA_ENTRY + V2_PERSONA_ENTRY,
            "v2 out of order" to V2_HEADER + V2_PERSONA_ENTRY + V2_KEY_ENTRY,
            "v2 unknown arm runs past the end" to V2_HEADER + byteArrayOf(0x7f, 0x00, 0x40) + ByteArray(8) + CUTOFF_BYTES,
            "v2 unknown arm out of order" to V2_HEADER + V2_UNKNOWN_ENTRY + V2_KEY_ENTRY,
            "truncated entry" to HEADER + entry.copyOf(entry.size - 1),
            "uncompressed lead byte" to HEADER + byteArrayOf(0x04) + POINT.copyOfRange(1, POINT.size) + CUTOFF_BYTES,
            "one subject twice" to HEADER + entry + entry,
            "out of order" to HEADER + HIGH_POINT + CUTOFF_BYTES + LOW_POINT + CUTOFF_BYTES,
        )
        val outcomes = corrupt.map { (name, bytes) ->
            val store = InMemoryDurableStore()
            store.write(key, bytes)
            val failure = assertFailsWith<IllegalStateException>(name) { RevocationList.open(store, key) }
            Triple(name, failure.message.orEmpty(), store.read(key))
        }
        assertAll(
            { assertEquals(corrupt.size, outcomes.size, "every corrupt blob was opened") },
            *outcomes.map { (name, message, left) ->
                {
                    assertContains(message, key.name, message = "$name: the message names the key")
                    assertContentEquals(corrupt.getValue(name), left, "$name: the bytes are left as they were")
                }
            }.toTypedArray(),
        )
    }

    @Test
    fun anUnreadableStoreFailsTheOpen() = runTest {
        // A store that cannot be read is not an empty one: the failure reaches the caller unchanged.
        val unavailable = StoreUnavailable()
        val store = object : DurableStore by InMemoryDurableStore() {
            override suspend fun read(key: StoreKey): ByteArray? = throw unavailable
        }
        val failure = assertFailsWith<StoreUnavailable> { RevocationList.open(store) }
        assertSame(unavailable, failure)
    }

    @Test
    fun revokeReturnsAfterTheWriteCommits() = runTest {
        val store = HeldFirstWriteStore()
        val list = RevocationList.open(store)

        val revoking = launch { list.revoke(PHONE, notBefore = 1_000) }
        runCurrent()
        val writesStartedWhileHeld = store.writesStarted
        val returnedWhileHeld = revoking.isCompleted
        val storedWhileHeld = store.inner.read(RevocationList.DEFAULT_STORE_KEY)

        store.release()
        revoking.join()
        val stored = RevocationList.open(store.inner).notBefore(PHONE)
        assertAll(
            { assertEquals(1, writesStartedWhileHeld, "the rig: the write reached the store and is held there") },
            { assertNull(storedWhileHeld, "the rig: nothing is committed while the write is held") },
            { assertTrue(!returnedWhileHeld, "revoke has not returned while its write is uncommitted") },
            { assertEquals(1_000L, stored, "and the write it waited for landed") },
        )
    }

    @Test
    fun concurrentRevokesNeverLoseOneInTheStore() = runTest {
        // Two revokes at once. Each writes the whole list, so if the first could compute its list,
        // let the second compute and write a newer one, and then write its own older one last, the
        // store would end up without the second revocation. The first write is held in the store
        // until the second revoke has had every chance to run.
        val store = HeldFirstWriteStore()
        val list = RevocationList.open(store)

        val first = launch { list.revoke(PHONE, notBefore = 1_000) }
        runCurrent()
        val firstHeld = store.writesStarted
        val second = launch { list.revoke(LAPTOP, notBefore = 2_000) }
        runCurrent()

        store.release()
        joinAll(first, second)
        val restarted = RevocationList.open(store.inner)
        assertAll(
            { assertEquals(1, firstHeld, "the rig: the first revoke's write is held in the store") },
            { assertEquals(2, store.writesCommitted, "both revokes wrote") },
            { assertEquals(1_000L, restarted.notBefore(PHONE), "the first revocation is in the store") },
            { assertEquals(2_000L, restarted.notBefore(LAPTOP), "and so is the second") },
        )
    }

    @Test
    fun aCancelledRevokesLateWriteCannotBuryALaterOne() = runTest {
        // `DurableStore.write` may commit after its caller stops waiting. If a cancelled revoke let go
        // of the list while its write was still in flight, the next revoke could commit a newer list,
        // and the orphaned older one would land on top of it. This store's first write carries on
        // after its caller is cancelled and commits only when released, after the second revoke.
        val store = OrphaningFirstWriteStore(backgroundScope)
        val list = RevocationList.open(store)

        val first = launch { list.revoke(PHONE, notBefore = 1_000) }
        runCurrent()
        val firstHeld = store.writesStarted
        first.cancel()
        runCurrent()
        val second = launch { list.revoke(LAPTOP, notBefore = 2_000) }
        runCurrent()

        store.release()
        runCurrent()
        joinAll(first, second)
        val restarted = RevocationList.open(store.inner)
        assertAll(
            { assertEquals(1, firstHeld, "the rig: the first revoke's write is held in the store") },
            { assertTrue(store.heldWriteCommitted, "the rig: the held write committed after its caller was cancelled") },
            { assertTrue(first.isCancelled, "the rig: the first revoke was cancelled") },
            { assertEquals(1_000L, restarted.notBefore(PHONE), "the cancelled revocation reached the store") },
            { assertEquals(2_000L, restarted.notBefore(LAPTOP), "and the later one was not buried under it") },
        )
    }

    @Test
    fun theLaterCutoffSurvivesARestart() = runTest {
        // `revoke` is monotone, and what reaches the store is the merged cutoff, never the argument.
        val store = InMemoryDurableStore()
        val list = RevocationList.open(store)
        list.revoke(PHONE, notBefore = 2_000)
        list.revoke(PHONE, notBefore = 1_000)
        val afterEarlier = RevocationList.open(store).notBefore(PHONE)

        // A restarted host's list starts from what the store held, so an earlier cutoff after the
        // restart still cannot pull it back.
        val restarted = RevocationList.open(store)
        restarted.revoke(PHONE, notBefore = 1_500)
        val afterRestart = RevocationList.open(store).notBefore(PHONE)
        assertAll(
            { assertEquals(2_000L, afterEarlier, "an earlier cutoff does not reach the store") },
            { assertEquals(2_000L, afterRestart, "nor after a restart") },
        )
    }

    @Test
    fun aFailedWriteIsMadeGoodByTheNextRevoke() = runTest {
        // A write that throws leaves the store's state unknown, and revoke throws with it. The cutoff
        // still holds in this process, since refusing the device is the safe side; and because every
        // revoke writes the whole list, retrying the same revoke puts it in the store.
        val store = FailFirstWriteStore()
        val list = RevocationList.open(store)
        assertFailsWith<WriteFailed> { list.revoke(PHONE, notBefore = 1_000) }
        val heldInProcess = list.notBefore(PHONE)
        val storedAfterFailure = store.inner.read(RevocationList.DEFAULT_STORE_KEY)

        list.revoke(PHONE, notBefore = 1_000)
        val stored = RevocationList.open(store.inner).notBefore(PHONE)
        assertAll(
            { assertEquals(1, store.failures, "the rig: the first write failed") },
            { assertNull(storedAfterFailure, "the rig: and nothing reached the store") },
            { assertEquals(1_000L, heldInProcess, "the cutoff holds in this process regardless") },
            { assertEquals(1_000L, stored, "the retried revoke stored it") },
        )
    }

    @Test
    fun v1PersistedLayoutStillReads() = runTest {
        // A host that revoked keys under the build before personas has a v1 list on disk; this build
        // opens it, and finds each key's cutoff under the key arm.
        val store = InMemoryDurableStore()
        store.write(RevocationList.DEFAULT_STORE_KEY, HEADER + POINT + CUTOFF_BYTES)
        val list = RevocationList.open(store)
        assertAll(
            { assertEquals(CUTOFF, list.notBefore(GrantSubject.Key(SUBJECT))) },
            { assertEquals(CUTOFF, list.notBefore(SUBJECT), "the key form reads the same entry") },
            { assertNull(list.notBefore(GrantSubject.Persona(PERSONA)), "a v1 list holds no persona") },
        )
    }

    @Test
    fun keyOnlyListIsWrittenAsV1() = runTest {
        // A host that only ever revokes keys must stay readable by the build before personas, which
        // refuses any other version: so its list is written byte for byte as that build wrote it.
        val store = InMemoryDurableStore()
        val list = RevocationList.open(store)
        list.revoke(GrantSubject.Key(SUBJECT), notBefore = CUTOFF)
        list.revoke(PHONE, notBefore = 1_000)
        val stored = assertNotNull(store.read(RevocationList.DEFAULT_STORE_KEY))
        val v1 = HEADER + listOf(SUBJECT to CUTOFF_BYTES, PHONE to 1_000L.toBigEndian())
            .sortedBy { it.first.value }
            .fold(byteArrayOf()) { out, (key, cutoff) -> out + key.compressedPoint() + cutoff }
        assertContentEquals(v1, stored)
    }

    @Test
    fun firstPersonaRevocationSwitchesToV2() = runTest {
        // The first persona revoked is the first entry v1 cannot hold, so that write, and every one
        // after it, is v2. A cutoff is never removed, so the list never goes back.
        val store = InMemoryDurableStore()
        val list = RevocationList.open(store)
        list.revoke(GrantSubject.Key(SUBJECT), notBefore = CUTOFF)
        val beforePersona = assertNotNull(store.read(RevocationList.DEFAULT_STORE_KEY))
        list.revoke(GrantSubject.Persona(PERSONA), notBefore = CUTOFF)
        val afterPersona = assertNotNull(store.read(RevocationList.DEFAULT_STORE_KEY))
        val restarted = RevocationList.open(store)
        assertAll(
            { assertEquals(0x01, beforePersona[MAGIC.size].toInt(), "rig: a key alone is written as v1") },
            { assertEquals(GOLDEN_V2, afterPersona.toHexString(), "then the list is v2, key entry first") },
            { assertEquals(CUTOFF, restarted.notBefore(GrantSubject.Key(SUBJECT)), "the key came through the switch") },
            { assertEquals(CUTOFF, restarted.notBefore(GrantSubject.Persona(PERSONA)), "and so did the persona") },
        )
    }

    @Test
    fun anUnknownSubjectArmRefusesTheWholeList() = runTest {
        // A later build may revoke a kind of subject this one has no arm for, and that entry may void
        // a pass this build does read: a cutoff on one pass, or on a key in one room. Skipping it
        // would let that device back in after a rollback, so the list is refused whole, as v1 refuses
        // a version it does not know, and the bytes are left for the later build.
        val key = StoreKey("host-7.revocations")
        val known = InMemoryDurableStore()
        known.write(key, V2_HEADER + V2_KEY_ENTRY)
        val control = RevocationList.open(known, key).notBefore(SUBJECT)
        val withUnknown = V2_HEADER + V2_KEY_ENTRY + V2_UNKNOWN_ENTRY
        val store = InMemoryDurableStore()
        store.write(key, withUnknown)
        val failure = assertFailsWith<IllegalStateException> { RevocationList.open(store, key) }
        val left = store.read(key)
        assertAll(
            { assertEquals(CUTOFF, control, "rig: the same list without the unknown entry opens") },
            { assertContains(failure.message.orEmpty(), key.name, message = "the refusal names the key") },
            { assertContentEquals(withUnknown, left, "the later build's bytes are left as they were") },
        )
    }

    @Test
    fun keyOnlyV2ListIsRewrittenAsV1() = runTest {
        // A v2 list that holds keys alone is one v1 could hold. Read, it is written back on its next
        // revoke as v1, so a host that rolls back to the build before personas can open it again.
        val store = InMemoryDurableStore()
        store.write(RevocationList.DEFAULT_STORE_KEY, V2_HEADER + V2_KEY_ENTRY)
        val list = RevocationList.open(store)
        val held = list.notBefore(SUBJECT)
        list.revoke(PHONE, notBefore = 1_000)
        val stored = assertNotNull(store.read(RevocationList.DEFAULT_STORE_KEY))
        val v1 = HEADER + listOf(SUBJECT to CUTOFF_BYTES, PHONE to 1_000L.toBigEndian())
            .sortedBy { it.first.value }
            .fold(byteArrayOf()) { out, (key, cutoff) -> out + key.compressedPoint() + cutoff }
        assertAll(
            { assertEquals(CUTOFF, held, "rig: the v2 list opened with its key") },
            { assertContentEquals(v1, stored, "written back as v1, the v2 key's cutoff kept") },
        )
    }

    @Test
    fun storedLayoutIsPinned() {
        // The bytes a host restart reads back are a format other versions must read: magic `KRL`,
        // version 1, then per subject its 33-byte compressed point and an 8-byte big-endian cutoff.
        val encoded = RevocationListLayout.encode(mapOf(GrantSubject.Key(SUBJECT) to CUTOFF))
        assertAll(
            { assertEquals(GOLDEN, encoded.toHexString()) },
            { assertEquals(mapOf<GrantSubject, Long>(GrantSubject.Key(SUBJECT) to CUTOFF), assertNotNull(RevocationListLayout.decode(encoded)).cutoffs) },
            { assertEquals(emptyMap(), assertNotNull(RevocationListLayout.decode(HEADER), "a header alone is an empty list").cutoffs) },
            { assertEquals(emptyMap(), assertNotNull(RevocationListLayout.decode(V2_HEADER), "a v2 header alone is an empty list").cutoffs) },
            {
                // The control for "out of order": the same two entries in the order the encoder writes them.
                val inOrder = HEADER + LOW_POINT + CUTOFF_BYTES + HIGH_POINT + CUTOFF_BYTES
                assertEquals(2, assertNotNull(RevocationListLayout.decode(inOrder), "two sorted entries decode").cutoffs.size)
            },
            {
                // The v2 control for "out of order", "twice" and "unknown arm out of order": the entries
                // in the order the encoder writes them, an unread arm last.
                val inOrder = V2_HEADER + V2_KEY_ENTRY + V2_PERSONA_ENTRY + V2_UNKNOWN_ENTRY
                assertEquals(2, assertNotNull(RevocationListLayout.decode(inOrder), "sorted v2 entries decode").cutoffs.size)
            },
        )
    }

    @Test
    fun storedLayoutDoesNotDependOnRevocationOrder() {
        val ab = RevocationListLayout.encode(linkedMapOf(GrantSubject.Key(PHONE) to 1L, GrantSubject.Key(LAPTOP) to 2L, GrantSubject.Key(TABLET) to 3L))
        val ba = RevocationListLayout.encode(linkedMapOf(GrantSubject.Key(TABLET) to 3L, GrantSubject.Key(LAPTOP) to 2L, GrantSubject.Key(PHONE) to 1L))
        val abV2 = RevocationListLayout.encode(linkedMapOf(GrantSubject.Persona(ALICE) to 1L, GrantSubject.Key(PHONE) to 2L, GrantSubject.Persona(BOB) to 3L))
        val baV2 = RevocationListLayout.encode(linkedMapOf(GrantSubject.Persona(BOB) to 3L, GrantSubject.Key(PHONE) to 2L, GrantSubject.Persona(ALICE) to 1L))
        assertAll(
            { assertContentEquals(ab, ba) },
            { assertContentEquals(abV2, baV2) },
        )
    }

    /** A store whose first write is held until [release]; every later write goes straight through. */
    private class HeldFirstWriteStore : DurableStore {
        val inner = InMemoryDurableStore()
        private val gate = CompletableDeferred<Unit>()
        var writesStarted = 0
            private set
        var writesCommitted = 0
            private set

        fun release() {
            gate.complete(Unit)
        }

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (writesStarted++ == 0) gate.await()
            inner.write(key, bytes)
            writesCommitted++
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    /**
     * A store whose first write commits in [scope], on its own, once [release]d; its caller only waits
     * for it, so cancelling the caller orphans the write rather than stopping it. `DurableStore.write`
     * allows exactly this. Every later write goes straight through.
     */
    private class OrphaningFirstWriteStore(private val scope: CoroutineScope) : DurableStore {
        val inner = InMemoryDurableStore()
        private val gate = CompletableDeferred<Unit>()
        var writesStarted = 0
            private set
        var heldWriteCommitted = false
            private set

        fun release() {
            gate.complete(Unit)
        }

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (writesStarted++ == 0) {
                scope.launch {
                    gate.await()
                    inner.write(key, bytes)
                    heldWriteCommitted = true
                }.join()
            } else {
                inner.write(key, bytes)
            }
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    /** A store whose first write throws [WriteFailed] before committing anything. */
    private class FailFirstWriteStore : DurableStore {
        val inner = InMemoryDurableStore()
        var failures = 0
            private set
        private var writes = 0

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (writes++ == 0) {
                failures++
                throw WriteFailed()
            }
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    private class StoreUnavailable : RuntimeException("the store cannot be read")

    private class WriteFailed : RuntimeException("the write failed")

    private companion object {
        /** Syntactically valid names for no particular key: the list compares names and never parses them. */
        fun syntheticKey(n: Int): DidKey = DidKey.ofCompressedPoint(ByteArray(33) { if (it == 0) 0x03 else (n + it).toByte() })

        val PHONE = syntheticKey(1)
        val LAPTOP = syntheticKey(2)
        val TABLET = syntheticKey(3)

        val POINT = ByteArray(33) { if (it == 0) 0x02 else 0x11 }
        val SUBJECT = DidKey.ofCompressedPoint(POINT)

        /** Two entries' points in the order the encoder sorts them: by the subject's name. */
        private val TWO_POINTS = listOf(POINT, ByteArray(33) { if (it == 0) 0x02 else 0x22 })
            .sortedBy { DidKey.ofCompressedPoint(it).value }
        val LOW_POINT = TWO_POINTS[0]
        val HIGH_POINT = TWO_POINTS[1]
        const val CUTOFF = 0x0102030405060708L
        val CUTOFF_BYTES = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val MAGIC = "KRL".encodeToByteArray()
        val HEADER = MAGIC + byteArrayOf(0x01)
        const val GOLDEN = "4b524c01" + "02" + "1111111111111111111111111111111111111111111111111111111111111111" + "0102030405060708"

        val V2_HEADER = MAGIC + byteArrayOf(0x02)
        val PERSONA_HASH = ByteArray(StatementHash.SIZE) { 0x33 }
        val PERSONA = PersonaId.of(StatementHash(PERSONA_HASH))
        val ALICE = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 0xa0.toByte() }))
        val BOB = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 0xb0.toByte() }))

        /** v2 entries, by hand: an arm tag, the subject's length as a big-endian u16, the subject, the cutoff. */
        val V2_KEY_ENTRY = byteArrayOf(0x01, 0x00, 0x21) + POINT + CUTOFF_BYTES
        val V2_PERSONA_ENTRY = byteArrayOf(0x02, 0x00, 0x20) + PERSONA_HASH + CUTOFF_BYTES

        /** An arm no build has yet, well framed: what a later build might write. */
        val V2_UNKNOWN_ENTRY = byteArrayOf(0x7f, 0x00, 0x03, 0x0a, 0x0b, 0x0c) + CUTOFF_BYTES

        const val GOLDEN_V2 = "4b524c02" +
            "01" + "0021" + "02" + "1111111111111111111111111111111111111111111111111111111111111111" + "0102030405060708" +
            "02" + "0020" + "3333333333333333333333333333333333333333333333333333333333333333" + "0102030405060708"

        fun Long.toBigEndian(): ByteArray = ByteArray(8) { (this ushr (56 - 8 * it)).toByte() }
    }
}
