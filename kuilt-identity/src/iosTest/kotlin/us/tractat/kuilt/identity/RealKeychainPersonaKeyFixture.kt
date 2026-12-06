@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package us.tractat.kuilt.identity

import platform.Security.errSecIO
import platform.Security.errSecItemNotFound
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture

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
 * What it cannot do is make the real Keychain refuse a write. **Failed write** is therefore a
 * [WriteFailingKeychain] in front of the real one, answering `errSecIO` to the next add or update
 * without passing it on: what the property gains from the real Keychain is that the item it holds is
 * the one from before the refused write.
 *
 * Each fixture has a fresh app id, so its own service. Nothing is deleted after a row: the nightly
 * creates the simulator for the run and deletes it after.
 */
internal fun realKeychainPersonaKeyFixture(): PersonaKeyStoreFixture {
    val keychain = WriteFailingKeychain(SecItemKeychain)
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
 * passed on: a refused write the real Keychain cannot be made to give. Set from the one `runTest`
 * thread that then calls it.
 */
private class WriteFailingKeychain(private val delegate: KeychainBackend) : KeychainBackend {
    var failNext: Boolean = false

    override fun copy(service: String, account: String): KeychainCopy = delegate.copy(service, account)

    override fun accounts(service: String): KeychainAccounts = delegate.accounts(service)

    override fun add(service: String, account: String, data: ByteArray): Int =
        if (consume()) errSecIO else delegate.add(service, account, data)

    override fun update(service: String, account: String, data: ByteArray): Int =
        if (consume()) errSecIO else delegate.update(service, account, data)

    override fun delete(service: String, account: String): Int = delegate.delete(service, account)

    private fun consume(): Boolean = failNext.also { failNext = false }
}
