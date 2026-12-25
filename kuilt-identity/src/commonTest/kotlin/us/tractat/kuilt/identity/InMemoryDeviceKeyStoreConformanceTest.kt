package us.tractat.kuilt.identity

import us.tractat.kuilt.conformance.DeviceKeyStoreConformanceSuite
import us.tractat.kuilt.conformance.DeviceKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair

/**
 * [InMemoryDeviceKeyStore] against the whole [DeviceKeyStoreConformanceSuite], on every target, on
 * real P-256 keys.
 *
 * It declares [DeviceKeyStoreFixture.KeepsNothing]: it has no medium, so every open is a new process
 * and a new device. The suite asserts that it really does forget, so the declaration is checked rather
 * than taken on trust. Every property `InMemoryDeviceKeyStoreTest` held by hand — the stable key, the
 * forced concurrent first calls, the newest grant per issuer and scope with its tie — is now a
 * property of the shared contract, stated here and on every platform store alike.
 *
 * The persona keys need a medium a reopen shares, so their fixture builds every store over one
 * in-process [InMemoryDeviceKeyStore.Medium]: a reopen is a new store over it, holding the same device
 * key, grants and persona records; a backup is a copy of its persona records; a failed write is the
 * medium refusing one; and a damaged key is a record the medium marks as failing its read-back.
 *
 * An unreadable key is the same mark. Nothing in memory has a read that can fail, so a record this
 * store cannot read and one that fails its read-back are one state here, and both refuse with
 * [IllegalStateException]. The unreadable-record property has its teeth in the platform stores, whose
 * reads can fail with an exception of their own.
 */
class InMemoryDeviceKeyStoreConformanceTest : DeviceKeyStoreConformanceSuite() {
    override suspend fun newFixture(): DeviceKeyStoreFixture =
        DeviceKeyStoreFixture.KeepsNothing { clock, beforeKeyIsMade -> InMemoryDeviceKeyStore.gatedBy(clock, beforeKeyIsMade) }

    override suspend fun newPersonaFixture(): PersonaKeyStoreFixture = object : PersonaKeyStoreFixture {
        private val medium = InMemoryDeviceKeyStore.Medium()

        override suspend fun newStore(): DeviceKeyStore = InMemoryDeviceKeyStore.over(medium)

        override suspend fun reopen(): DeviceKeyStore = InMemoryDeviceKeyStore.over(medium)

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val records = medium.snapshot()
            return PersonaKeyStoreBackup { medium.restore(records) }
        }

        override fun failNextWrite() = medium.failNextWrite()

        override suspend fun damageKey(handle: PersonaKeyHandle) = medium.damage(handle)

        override suspend fun makeUnreadable(handle: PersonaKeyHandle) = medium.damage(handle)

        // A map and a mutex in this process: none of these can fail.
        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        override suspend fun breakListing(): PersonaKeyStoreRepair? = null

        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair? = null

        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        override suspend fun refuseChanges(): PersonaKeyStoreRepair? = null
    }
}
