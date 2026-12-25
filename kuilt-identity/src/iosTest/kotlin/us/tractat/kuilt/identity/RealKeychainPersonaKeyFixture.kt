@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package us.tractat.kuilt.identity

import platform.Security.errSecDecode
import platform.Security.errSecIO
import platform.Security.errSecInteractionNotAllowed
import platform.Security.errSecSuccess
import platform.Security.errSecItemNotFound
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair

/**
 * The persona half of [RealKeychainDeviceKeyStoreConformanceTest]'s fixture, over the **real** Keychain,
 * [SecItemKeychain], where [keychainPersonaKeyFixture] is the same fixture over [FakeKeychain]. It runs
 * only where that class does, in `iosSimulatorArm64RealKeychainTest`.
 *
 * What this adds over the fake: that listing a service's items, adding one under a handle, updating
 * its data in place and deleting it answer the store the way [FakeKeychain] assumes, and that a key and
 * its head the real Keychain holds come back through every reopen, restore and damage the suite puts
 * them through. The hooks write through `SecItem*`:
 *
 * - **backup:** every item in the fixture's service read, and on restore every item there deleted and
 *   the backup's added back;
 * - **damaged key:** the item's data updated to half its length.
 *
 * What it cannot do is make the real Keychain refuse a write, or refuse to read one item. **Failed
 * write** is therefore a [FaultingKeychain] in front of the real one, answering `errSecIO` to the next
 * add or update without passing it on: what the property gains from the real Keychain is that the item
 * it holds is the one from before the refused write. **Unreadable key** is the same wrapper answering
 * `errSecDecode`, a failure of that one item, to every copy of an item the real Keychain holds, until
 * it is deleted: what the property gains is that the real delete still removes it.
 *
 * Each fixture has a fresh app id, so its own service. Nothing is deleted after a row: the nightly
 * creates the simulator for the run and deletes it after.
 */
internal fun realKeychainPersonaKeyFixture(): PersonaKeyStoreFixture {
    val keychain = FaultingKeychain(SecItemKeychain)
    val appId = freshAppId()
    val applicationSupport = freshDirectory("kuilt-real-keychain-persona")
    val service = KEYCHAIN_SERVICE_PREFIX + appId
    return object : PersonaKeyStoreFixture {
        override suspend fun newStore(): DeviceKeyStore = keychainDeviceKeyStore(appId, applicationSupport, keychain) {}

        override suspend fun reopen(): DeviceKeyStore = keychainDeviceKeyStore(appId, applicationSupport, keychain) {}

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val items = accountsIn(service).associateWith { account ->
                val found = SecItemKeychain.copy(service, account)
                checkStatus(found.status, "backing up $account")
                checkNotNull(found.data) { "precondition: $account has data to back up" }
            }
            return PersonaKeyStoreBackup {
                accountsIn(service).forEach { checkStatus(SecItemKeychain.delete(service, it), "clearing $it for the restore") }
                items.forEach { (account, data) -> checkStatus(SecItemKeychain.add(service, account, data), "restoring $account") }
            }
        }

        override fun failNextWrite() {
            keychain.failNext = true
        }

        override suspend fun damageKey(handle: PersonaKeyHandle) {
            val found = SecItemKeychain.copy(service, handle.value)
            checkStatus(found.status, "reading the persona key to damage")
            val held = checkNotNull(found.data) { "precondition: a persona key item to damage" }
            checkStatus(SecItemKeychain.update(service, handle.value, held.copyOf(held.size / 2)), "damaging the persona key")
        }

        override suspend fun makeUnreadable(handle: PersonaKeyHandle) {
            checkStatus(SecItemKeychain.copy(service, handle.value).status, "reading the persona key to make unreadable")
            keychain.unreadable += service to handle.value
        }

        /** The handle's lock is a mutex in this process: taking it cannot fail. */
        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        /** The wrapper answers `errSecInteractionNotAllowed` to a listing, which the real Keychain cannot be made to. */
        override suspend fun breakListing(): PersonaKeyStoreRepair {
            keychain.refusesToList = true
            return PersonaKeyStoreRepair { keychain.refusesToList = false }
        }

        /** The wrapper answers `errSecIO` to a delete of the item, which stays: the real Keychain cannot be made to. */
        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            keychain.undeletable = service to handle.value
            return PersonaKeyStoreRepair { keychain.undeletable = null }
        }

        /** A Keychain that reads and refuses every change is no state it is known to have; [breakErase] refuses one. */
        override suspend fun refuseChanges(): PersonaKeyStoreRepair? = null

        /** The wrapper answers `errSecInteractionNotAllowed` to every copy, as a Keychain not yet unlocked does. */
        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair {
            keychain.refusesToCopy = true
            return PersonaKeyStoreRepair { keychain.refusesToCopy = false }
        }
    }
}

/** Every account in [service] in the real Keychain, or none. */
internal fun accountsIn(service: String): List<String> {
    val listed = SecItemKeychain.accounts(service)
    if (listed.status == errSecItemNotFound) return emptyList()
    checkStatus(listed.status, "listing $service")
    return listed.accounts
}

/**
 * [delegate], except that once [failNext] is set the next add or update answers `errSecIO` and is not
 * passed on: a refused write the real Keychain cannot be made to give. And a copy of an item in
 * [unreadable] that the real Keychain holds answers `errSecDecode`, until the item is
 * deleted: a refused read it cannot be made to give for one item. Set from the one `runTest` thread
 * that then calls it.
 */
private class FaultingKeychain(private val delegate: KeychainBackend) : KeychainBackend {
    var failNext: Boolean = false

    /** While set, a listing answers `errSecInteractionNotAllowed` and is not passed on. */
    var refusesToList: Boolean = false

    /** While set, a delete of the item under this service and account answers `errSecIO` and is not passed on. */
    var undeletable: Pair<String, String>? = null

    /** While set, a copy of any item answers `errSecInteractionNotAllowed` and is not passed on. */
    var refusesToCopy: Boolean = false

    val unreadable: MutableSet<Pair<String, String>> = HashSet()

    override fun copy(service: String, account: String): KeychainCopy {
        if (refusesToCopy) return KeychainCopy(errSecInteractionNotAllowed, null)
        val found = delegate.copy(service, account)
        return if (found.status == errSecSuccess && service to account in unreadable) KeychainCopy(errSecDecode, null) else found
    }

    override fun accounts(service: String): KeychainAccounts =
        if (refusesToList) KeychainAccounts(errSecInteractionNotAllowed, emptyList()) else delegate.accounts(service)

    override fun add(service: String, account: String, data: ByteArray): Int =
        if (consume()) errSecIO else delegate.add(service, account, data)

    override fun update(service: String, account: String, data: ByteArray): Int =
        if (consume()) errSecIO else delegate.update(service, account, data)

    override fun delete(service: String, account: String): Int =
        if (service to account == undeletable) errSecIO else delegate.delete(service, account).also { if (it == errSecSuccess) unreadable -= service to account }

    private fun consume(): Boolean = failNext.also { failNext = false }
}
