package us.tractat.kuilt.identity

import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreConformanceSuite
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture

/**
 * [InMemoryPersonaKeyStore] against the whole [PersonaKeyStoreConformanceSuite], on every target, on
 * real P-256 keys.
 *
 * Its medium is an in-process [InMemoryPersonaKeyStore.Medium]: a reopen is a new store over the
 * same medium, a backup is a copy of its records, and a failed write is the medium refusing one. Its
 * device store is a separate [InMemoryDeviceKeyStore], reached through a new delegating object on each
 * call, so `deviceKeyIsUntouchedByPersonaKeys` passes here by construction until the two stores fold
 * into one.
 */
class InMemoryPersonaKeyStoreConformanceTest : PersonaKeyStoreConformanceSuite() {
    override suspend fun newFixture(): PersonaKeyStoreFixture = object : PersonaKeyStoreFixture {
        private val medium = InMemoryPersonaKeyStore.Medium()
        private val devices = InMemoryDeviceKeyStore()

        override suspend fun newStore(): PersonaKeyStore = InMemoryPersonaKeyStore.over(medium)

        override suspend fun reopen(): PersonaKeyStore = InMemoryPersonaKeyStore.over(medium)

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val records = medium.snapshot()
            return PersonaKeyStoreBackup { medium.restore(records) }
        }

        override fun failNextWrite() = medium.failNextWrite()

        override suspend fun damageKey(handle: PersonaKeyHandle) = medium.damage(handle)

        /** A new object each call, over the one in-memory device store that stands in for the medium. */
        override suspend fun deviceKeyStore(): DeviceKeyStore = object : DeviceKeyStore by devices {}
    }
}
