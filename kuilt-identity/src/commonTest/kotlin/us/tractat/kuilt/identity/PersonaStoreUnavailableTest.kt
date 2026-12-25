@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * [PersonaStore] over a key store that fails as a whole (#4411): the failure reaches the caller
 * unchanged, and no persona is hidden for it, where one unreadable record hides its own persona.
 */
class PersonaStoreUnavailableTest {
    private val scheme = FakeKeyScheme(Random(4411))
    private val durable = InMemoryDurableStore()
    private val keys = Rigged(
        InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) },
    )

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys, scheme)

    private suspend fun stored(): ByteArray? = durable.read(PersonaStore.DEFAULT_STORE_KEY)

    /** One handle's failure is thrown by [PersonaStore.open], though the other persona reads. */
    @Test
    fun aStoreFailureReadingOneKeyFailsTheOpen() = runTest {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        val before = stored()

        keys.failRead = a.key.handle to IllegalStateException("rig: one unreadable record")
        val hidden = open().personas().map { it.id }
        val failure = PersonaKeyStoreUnavailableException("rig: the lock cannot be taken")
        keys.failRead = a.key.handle to failure
        val thrown = assertFailsWith<PersonaKeyStoreUnavailableException> { open() }
        keys.failRead = null
        val after = open().personas().map { it.id }.toSet()
        val bytesAfter = stored()

        assertAll(
            { assertEquals(listOf(b.id), hidden, "control: one unreadable record hides its persona alone") },
            { assertSame(failure, thrown, "the store's failure is thrown unchanged") },
            { assertEquals(setOf(a.id, b.id), after, "and both personas open once it passes") },
            { assertContentEquals(before, bytesAfter, "nothing was rewritten by the failed open") },
        )
    }

    @Test
    fun aStoreFailureReadingAHeadFailsTheOpen() = runTest {
        val a = open().mint(Random(1))
        val failure = PersonaKeyStoreUnavailableException("rig: the directory is out of reach")
        keys.failHead = a.key.handle to failure
        assertSame(failure, assertFailsWith<PersonaKeyStoreUnavailableException> { open() })
    }

    @Test
    fun aStoreFailureListingFailsTheOpen() = runTest {
        open().mint(Random(1))
        val failure = PersonaKeyStoreUnavailableException("rig: the keys cannot be listed")
        keys.failListing = failure
        assertSame(failure, assertFailsWith<PersonaKeyStoreUnavailableException> { open() })
    }

    /**
     * A forget [PersonaStore.open] finishes is kept for later when the key store refuses that one erase,
     * and the store opens. When the store itself has failed, the open fails too, with the mark kept.
     */
    @Test
    fun aStoreFailureFinishingAForgetFailsTheOpenAndKeepsTheMark() = runTest {
        val store = open()
        val gone = store.mint(Random(1))
        val kept = store.mint(Random(2))
        keys.failForget = IllegalStateException("rig: this erase is refused")
        assertFailsWith<IllegalStateException> { store.forget(gone.id) }
        val openedOver = open().personas().map { it.id }

        val failure = PersonaKeyStoreUnavailableException("rig: the lock cannot be taken")
        keys.failForget = failure
        val thrown = assertFailsWith<PersonaKeyStoreUnavailableException> { open() }
        keys.failForget = null
        val after = open().personas().map { it.id }
        val handles = keys.personaKeyHandles()

        assertAll(
            { assertEquals(listOf(kept.id), openedOver, "control: one refused erase leaves the store open") },
            { assertSame(failure, thrown) },
            { assertEquals(listOf(kept.id), after) },
            { assertEquals(listOf(kept.key.handle), handles, "the kept mark let the next open finish the forget") },
        )
    }

    /** A mint that threw is retried on its own key: the store's failure says nothing about that key. */
    @Test
    fun aStoreFailureIsNotAnUnreadableMintKey() = runTest {
        val store = open()
        keys.failNextSign = PersonaKeyStoreUnavailableException("rig: the lock cannot be taken")
        val first = assertFailsWith<PersonaKeyStoreUnavailableException> { store.mint(Random(1)) }
        val handle = keys.personaKeyHandles().single()
        val failure = PersonaKeyStoreUnavailableException("rig: still")
        keys.failRead = handle to failure
        val second = assertFailsWith<PersonaKeyStoreUnavailableException> { store.mint(Random(1)) }
        keys.failRead = null
        val minted = store.mint(Random(1))

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(first) },
            { assertSame(failure, second, "not an UnreadableMintKeyException") },
            { assertEquals(handle, minted.key.handle, "the retry finishes the first mint's key") },
        )
    }

    private class Rigged(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var failRead: Pair<PersonaKeyHandle, Exception>? = null
        var failHead: Pair<PersonaKeyHandle, Exception>? = null
        var failListing: Exception? = null
        var failForget: Exception? = null
        var failNextSign: Exception? = null

        override suspend fun newPersonaKey(): PersonaDeviceKey = Key(inner.newPersonaKey())

        override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? {
            failRead?.let { (rigged, failure) -> if (handle == rigged) throw failure }
            return inner.personaKey(handle)?.let(::Key)
        }

        override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
            failListing?.let { throw it }
            return inner.personaKeyHandles()
        }

        override suspend fun forgetPersonaKey(handle: PersonaKeyHandle) {
            failForget?.let { throw it }
            inner.forgetPersonaKey(handle)
        }

        private inner class Key(private val key: PersonaDeviceKey) : PersonaDeviceKey by key {
            override suspend fun lastSigned(): ByteArray? {
                failHead?.let { (rigged, failure) -> if (handle == rigged) throw failure }
                return key.lastSigned()
            }

            override suspend fun signNext(
                compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
                wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
            ): SignedNext {
                failNextSign?.let { failNextSign = null; throw it }
                return key.signNext(compose, wire)
            }
        }
    }
}
