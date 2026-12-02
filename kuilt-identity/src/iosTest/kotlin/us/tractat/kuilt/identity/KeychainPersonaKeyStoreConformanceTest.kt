package us.tractat.kuilt.identity

import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreConformanceSuite
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture

/**
 * The iOS store's persona keys against the whole [PersonaKeyStoreConformanceSuite], over a
 * [FakeKeychain] and a fresh Application Support directory per fixture. Every reopen is a new store
 * over the same fake Keychain, service and directory, sharing no memory with the last but the
 * process-wide per-handle mutexes.
 *
 * It runs the store's own logic over a fake of the Keychain, because the simulator test binary a
 * default Gradle run spawns has no Keychain; [RealKeychainPersonaKeyStoreConformanceTest] runs the same
 * suite over the real one. The hooks leave the fake as each failure would leave the real Keychain:
 *
 * - **failed write:** the next `SecItemAdd` or `SecItemUpdate` answers `errSecIO` and changes nothing.
 *   In `signNext` that is the one update that carries the head, since the key and the head are one item.
 * - **damaged key:** the item's data cut to half its length, so it is no longer a record.
 * - **backup:** a copy of every item in the fake, put back whole.
 */
class KeychainPersonaKeyStoreConformanceTest : PersonaKeyStoreConformanceSuite() {
    override suspend fun newFixture(): PersonaKeyStoreFixture {
        val keychain = FakeKeychain()
        val appId = freshAppId()
        val applicationSupport = freshDirectory("kuilt-keychain-persona")
        val service = KEYCHAIN_SERVICE_PREFIX + appId
        return object : PersonaKeyStoreFixture {
            override suspend fun newStore(): PersonaKeyStore = keychainDeviceKeyStore(appId, applicationSupport, keychain) {}

            override suspend fun reopen(): PersonaKeyStore = keychainDeviceKeyStore(appId, applicationSupport, keychain) {}

            override suspend fun snapshot(): PersonaKeyStoreBackup {
                val items = keychain.snapshot()
                return PersonaKeyStoreBackup { keychain.restore(items) }
            }

            override fun failNextWrite() = keychain.failNextWrite()

            override suspend fun damageKey(handle: PersonaKeyHandle) {
                val held = checkNotNull(keychain.held(service, handle.value)) { "precondition: a persona key item to damage" }
                keychain.plant(service, handle.value, held.copyOf(held.size / 2))
            }

            override suspend fun deviceKeyStore(): DeviceKeyStore = keychainDeviceKeyStore(appId, applicationSupport, keychain) {}
        }
    }
}
