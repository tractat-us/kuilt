package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import platform.Security.errSecInteractionNotAllowed
import platform.Security.errSecItemNotFound
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What the iOS store promises for persona keys beyond the shared contract
 * ([KeychainDeviceKeyStoreConformanceTest], over [keychainPersonaKeyFixture]): where each key lives in the Keychain, that the head goes
 * in the key's own item in one update, and that a Keychain which cannot answer is never read as one
 * holding no keys. Over [FakeKeychain].
 */
class KeychainPersonaKeyStoreTest {

    /**
     * A persona key is one item, account = its handle, in the device key's service: made by one add,
     * and every `signNext` after is exactly one update of that item and nothing else. One update is the
     * whole write, so a crash leaves the key with its old head or its new one, never a key without its
     * head.
     */
    @Test
    fun keyAndHeadAreOneItemWrittenByOneUpdate() = runTest {
        val keychain = FakeKeychain()
        val appId = freshAppId()
        val service = KEYCHAIN_SERVICE_PREFIX + appId
        val support = freshDirectory("kuilt-keychain-persona")
        val store = keychainDeviceKeyStore(appId, support, keychain) {}

        val key = store.newPersonaKey()
        val addsAfterMint = keychain.adds
        val itemAfterMint = keychain.held(service, key.handle.value)
        val writes = (1..SIGNS).map {
            val adds = keychain.adds
            val updates = keychain.updates
            val deletes = keychain.deletes
            val signed = key.signNext({ seq, _ -> personaLayout(seq) }, { layout, signature -> layout + signature.value })
            Triple(keychain.adds - adds, keychain.updates - updates, keychain.deletes - deletes) to signed
        }
        val item = assertNotNull(keychain.held(service, key.handle.value), "the key's item is under its handle")
        val head = keychainDeviceKeyStore(appId, support, keychain) {}.personaKey(key.handle)?.lastSigned()
        val lastWire = writes.last().second.let { it.layout + it.signature.value }

        assertAll(
            { assertEquals(1, addsAfterMint, "a new key is one add") },
            { assertNotNull(itemAfterMint, "under account = handle, in the app's service") },
            { assertTrue(writes.all { it.first == Triple(0, 1, 0) }, "each signNext is one update and nothing else: ${writes.map { it.first }}") },
            { assertTrue(item.decodeToString().contains("\"head\""), "the head is in the key's own item") },
            { assertContentEquals(lastWire, head, "and reads back as the last statement's wire") },
        )
    }

    /**
     * A Keychain that cannot answer (before the first unlock after a restart) is never read as one that
     * holds no persona keys: every call throws the store's failure, rather than answer none. A caller that took an
     * empty listing at its word would mint a second persona over keys it could not see.
     */
    @Test
    fun aKeychainThatCannotAnswerIsNeverReadAsEmpty() = runTest {
        val keychain = FakeKeychain()
        val appId = freshAppId()
        val support = freshDirectory("kuilt-keychain-persona")
        val made = keychainDeviceKeyStore(appId, support, keychain) {}.newPersonaKey()
        val store = keychainDeviceKeyStore(appId, support, keychain) {}
        val listedBefore = store.personaKeyHandles()
        val held = assertNotNull(store.personaKey(made.handle), "precondition: the key reads while the Keychain answers")

        keychain.refusing = errSecInteractionNotAllowed
        val listing = thrownBy { store.personaKeyHandles() }
        val reading = thrownBy { store.personaKey(made.handle) }
        val minting = thrownBy { store.newPersonaKey() }
        val head = thrownBy { held.lastSigned() }
        val signing = thrownBy { held.signNext({ seq, _ -> byteArrayOf(seq.toByte()) }) { layout, _ -> layout } }
        val forgetting = thrownBy { store.forgetPersonaKey(made.handle) }
        keychain.refusing = null
        val listedAfter = store.personaKeyHandles()

        assertAll(
            { assertEquals(listOf(made.handle), listedBefore, "precondition: the key is listed while the Keychain answers") },
            { assertIs<PersonaKeyStoreUnavailableException>(listing, "listing throws the store's failure rather than answer none") },
            { assertIs<PersonaKeyStoreUnavailableException>(reading, "reading throws it rather than answer no key: $reading") },
            { assertIs<PersonaKeyStoreUnavailableException>(minting, "minting throws it: $minting") },
            { assertIs<PersonaKeyStoreUnavailableException>(head, "reading a held key's head throws it: $head") },
            { assertIs<PersonaKeyStoreUnavailableException>(signing, "signing throws it: $signing") },
            { assertIs<PersonaKeyStoreUnavailableException>(forgetting, "forgetting throws it: $forgetting") },
            { assertTrue("OSStatus $errSecInteractionNotAllowed" in reading?.message.orEmpty(), "naming the status: ${reading?.message}") },
            { assertEquals(listOf(made.handle), listedAfter, "and the key is there once it answers, alone") },
        )
    }

    /**
     * [PersonaStore.open] reads every bound key before it lists the service. A phone unlocked between the
     * two refuses each key and then lists them all, so the refused reads alone must fail the open: were
     * each one record's failure, the open would succeed with every persona hidden.
     */
    @Test
    fun aKeychainUnlockedBeforeTheListingStillFailsTheOpenAndHidesNoPersona() = runTest {
        val keychain = FakeKeychain()
        val appId = freshAppId()
        val support = freshDirectory("kuilt-keychain-persona")
        val durable = InMemoryDurableStore()
        val minting = PersonaStore.open(durable, keychainDeviceKeyStore(appId, support, keychain) {})
        val minted = setOf(minting.mint(Random(1)).id, minting.mint(Random(2)).id)
        val keys = keychainDeviceKeyStore(appId, support, keychain) {}

        keychain.refusingToCopy = errSecInteractionNotAllowed
        val listed = keys.personaKeyHandles().size
        var opened: PersonaStore? = null
        val refused = thrownBy { opened = PersonaStore.open(durable, keys) }
        keychain.refusingToCopy = null
        val after = PersonaStore.open(durable, keys).personas().map { it.id }.toSet()

        assertAll(
            { assertEquals(2, listed, "rig: the service lists while its items are refused") },
            { assertIs<PersonaKeyStoreUnavailableException>(refused, "open: $refused, or it opened with ${opened?.personas()?.size} of 2 personas") },
            { assertEquals(minted, after, "both personas open once the Keychain answers") },
        )
    }

    /** A Keychain locked for the whole of [PersonaStore.open] fails it, and no persona is hidden by it. */
    @Test
    fun aLockedKeychainFailsThePersonaStoresOpenAndHidesNoPersona() = runTest {
        val keychain = FakeKeychain()
        val appId = freshAppId()
        val support = freshDirectory("kuilt-keychain-persona")
        val durable = InMemoryDurableStore()
        val minted = PersonaStore.open(durable, keychainDeviceKeyStore(appId, support, keychain) {}).mint(Random(1))
        val keys = keychainDeviceKeyStore(appId, support, keychain) {}

        keychain.refusing = errSecInteractionNotAllowed
        val locked = thrownBy { PersonaStore.open(durable, keys) }
        keychain.refusing = null
        val unlocked = PersonaStore.open(durable, keys)

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(locked, "the open fails as the store") },
            { assertEquals(listOf(minted.id), unlocked.personas().map { it.id }, "and the persona is there once the Keychain answers") },
        )
    }

    /**
     * [DeviceKeyStore.forget] leaves no item in the app's service: the device key's item and every
     * persona key's item go, read straight from the Keychain rather than through the store's listing.
     * Another app's service is not touched. The shared contract
     * (`DeviceKeyStoreConformanceSuite.forgetErasesEveryPersonaKeyAndHead`) says the same through the
     * store; this pins where the Keychain items are.
     */
    @Test
    fun forgettingTheDeviceKeyDeletesEveryItemInItsService() = runTest {
        val keychain = FakeKeychain()
        val appId = freshAppId()
        val service = KEYCHAIN_SERVICE_PREFIX + appId
        val otherService = KEYCHAIN_SERVICE_PREFIX + freshAppId()
        val support = freshDirectory("kuilt-keychain-persona")
        val store = keychainDeviceKeyStore(appId, support, keychain) {}
        store.deviceKey()
        val key = store.newPersonaKey()
        key.signNext({ seq, _ -> personaLayout(seq) }, { layout, signature -> layout + signature.value })
        keychain.plant(otherService, KEYCHAIN_ACCOUNT, byteArrayOf(1))
        val heldBefore = keychain.accounts(service).accounts

        store.forget()
        val heldAfter = keychain.accounts(service)

        assertAll(
            { assertEquals(listOf(KEYCHAIN_ACCOUNT, key.handle.value).sorted(), heldBefore, "precondition: the device key and the persona key are items") },
            { assertEquals(errSecItemNotFound, heldAfter.status, "no item is left in the service: ${heldAfter.accounts}") },
            { assertNotNull(keychain.held(otherService, KEYCHAIN_ACCOUNT), "another app's item is not touched") },
        )
    }

    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        e
    }

    private companion object {
        const val SIGNS = 3
    }
}

/** A persona-tagged layout carrying [seq], distinct per seq: the header every persona statement opens with. */
internal fun personaLayout(seq: Long): ByteArray {
    val tag = "kuilt/persona-ios-test".encodeToByteArray()
    return byteArrayOf(0, tag.size.toByte()) + tag + 1 + byteArrayOf(0, Long.SIZE_BYTES.toByte()) +
        ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (Long.SIZE_BYTES - 1 - it))).toByte() }
}
