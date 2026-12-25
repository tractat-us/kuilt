package us.tractat.kuilt.identity

import platform.Security.errSecInteractionNotAllowed
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair

/**
 * The persona half of [KeychainDeviceKeyStoreConformanceTest]'s fixture, over a [FakeKeychain] and a
 * fresh Application Support directory. Every reopen is a new store over the same fake Keychain, service
 * and directory, sharing no memory with the last but the process-wide per-handle mutexes.
 *
 * It runs the store's own logic over a fake of the Keychain, because the simulator test binary a
 * default Gradle run spawns has no Keychain; [realKeychainPersonaKeyFixture] is the same fixture over
 * the real one. The hooks leave the fake as each failure would leave the real Keychain:
 *
 * - **failed write:** the next `SecItemAdd` or `SecItemUpdate` answers `errSecIO` and changes nothing.
 *   In `signNext` that is the one update that carries the head, since the key and the head are one item.
 * - **damaged key:** the item's data cut to half its length, so it is no longer a record.
 * - **unreadable key:** every copy of the item answers `errSecDecode` until it is deleted. It is not
 *   `errSecInteractionNotAllowed`, which a locked Keychain answers for every item, not for one.
 * - **backup:** a copy of every item in the fake, put back whole.
 */
internal fun keychainPersonaKeyFixture(): PersonaKeyStoreFixture {
    val keychain = FakeKeychain()
    val appId = freshAppId()
    val applicationSupport = freshDirectory("kuilt-keychain-persona")
    val service = KEYCHAIN_SERVICE_PREFIX + appId
    return object : PersonaKeyStoreFixture {
        override suspend fun newStore(): DeviceKeyStore = keychainDeviceKeyStore(appId, applicationSupport, keychain) {}

        override suspend fun reopen(): DeviceKeyStore = keychainDeviceKeyStore(appId, applicationSupport, keychain) {}

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val items = keychain.snapshot()
            return PersonaKeyStoreBackup { keychain.restore(items) }
        }

        override fun failNextWrite() = keychain.failNextWrite()

        override suspend fun damageKey(handle: PersonaKeyHandle) {
            val held = checkNotNull(keychain.held(service, handle.value)) { "precondition: a persona key item to damage" }
            keychain.plant(service, handle.value, held.copyOf(held.size / 2))
        }

        override suspend fun makeUnreadable(handle: PersonaKeyHandle) {
            check(keychain.refuseReads(service, handle.value)) { "precondition: a persona key item to make unreadable" }
        }

        /** The handle's lock is a mutex in this process: taking it cannot fail. */
        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        /** Listing the service answers `errSecInteractionNotAllowed`; each item still reads. */
        override suspend fun breakListing(): PersonaKeyStoreRepair {
            keychain.refusingToList = errSecInteractionNotAllowed
            return PersonaKeyStoreRepair { keychain.refusingToList = null }
        }

        /** Deleting the item answers `errSecIO`, and it stays. */
        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            keychain.undeletable = service to handle.value
            return PersonaKeyStoreRepair { keychain.undeletable = null }
        }

        /** A Keychain that reads and refuses every change is no state it is known to have; [breakErase] refuses one. */
        override suspend fun refuseChanges(): PersonaKeyStoreRepair? = null

        /** Every call answers `errSecInteractionNotAllowed`, as before the first unlock after a restart. */
        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair {
            keychain.refusing = errSecInteractionNotAllowed
            return PersonaKeyStoreRepair { keychain.refusing = null }
        }
    }
}
