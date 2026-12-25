package us.tractat.kuilt.identity

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import platform.Security.errSecDecode
import platform.Security.errSecDuplicateItem
import platform.Security.errSecIO
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess

/**
 * A [KeychainBackend] over a map, answering the `OSStatus`es the real Keychain answers for the same
 * calls: `errSecItemNotFound` for a missing item, `errSecDuplicateItem` for adding one that exists.
 *
 * What it cannot be: the Keychain. It keeps no accessibility class or sync flag — those are the add
 * query's, pinned by `KeychainDeviceKeyStoreTest.keychainItemIsThisDeviceOnlyAndUnsynced` — and which
 * status a real Keychain answers for each fault is this fake's assumption. The run against a real
 * Keychain on a booted simulator is #3310's.
 *
 * Every member holds one lock, so the real-thread persona test can drive it from several threads, as
 * the real Keychain may be. The hooks ([refusing], [beforeNextAdd], [answeringWithoutData]) are set
 * from one test thread before the calls they rig.
 */
internal class FakeKeychain : KeychainBackend {
    private val lock = reentrantLock()
    private val items = HashMap<Pair<String, String>, ByteArray>()
    private var failNext = false
    private val unreadable = HashSet<Pair<String, String>>()

    /** While set, every call answers this status, as a Keychain that cannot be reached right now. */
    var refusing: Int? = null

    /** While set, [accounts] alone answers this status, as a Keychain that will not list the service. */
    var refusingToList: Int? = null

    /**
     * While set, every [copy] answers this status, and [accounts] still lists: a phone unlocked after an
     * item was refused and before the service was listed.
     */
    var refusingToCopy: Int? = null

    /** While set, deleting the item under this service and account answers `errSecIO`, and it stays. */
    var undeletable: Pair<String, String>? = null

    /** Runs once, inside the next [add], before it looks: how another process gets there first. */
    var beforeNextAdd: (() -> Unit)? = null

    var adds: Int = 0
        private set

    var updates: Int = 0
        private set

    var deletes: Int = 0
        private set

    /** While set, a copy of an item that exists answers success with no data. */
    var answeringWithoutData: Boolean = false

    override fun copy(service: String, account: String): KeychainCopy = lock.withLock {
        (refusing ?: refusingToCopy)?.let { return KeychainCopy(it, null) }
        val held = items[service to account] ?: return KeychainCopy(errSecItemNotFound, null)
        if (service to account in unreadable) return KeychainCopy(errSecDecode, null)
        if (answeringWithoutData) return KeychainCopy(errSecSuccess, null)
        KeychainCopy(errSecSuccess, held.copyOf())
    }

    override fun accounts(service: String): KeychainAccounts = lock.withLock {
        (refusing ?: refusingToList)?.let { return KeychainAccounts(it, emptyList()) }
        val accounts = items.keys.filter { it.first == service }.map { it.second }.sorted()
        if (accounts.isEmpty()) KeychainAccounts(errSecItemNotFound, emptyList()) else KeychainAccounts(errSecSuccess, accounts)
    }

    override fun add(service: String, account: String, data: ByteArray): Int = lock.withLock {
        refusing?.let { return it }
        beforeNextAdd?.also { beforeNextAdd = null }?.invoke()
        if (service to account in items) return errSecDuplicateItem
        if (consumeFailure()) return errSecIO
        adds++
        items[service to account] = data.copyOf()
        errSecSuccess
    }

    override fun update(service: String, account: String, data: ByteArray): Int = lock.withLock {
        refusing?.let { return it }
        if (service to account !in items) return errSecItemNotFound
        if (consumeFailure()) return errSecIO
        updates++
        items[service to account] = data.copyOf()
        errSecSuccess
    }

    override fun delete(service: String, account: String): Int = lock.withLock {
        refusing?.let { return it }
        if (service to account == undeletable) return errSecIO
        if (items.remove(service to account) == null) return errSecItemNotFound
        unreadable -= service to account
        deletes++
        errSecSuccess
    }

    fun held(service: String, account: String): ByteArray? = lock.withLock { items[service to account]?.copyOf() }

    /** Holds [data] under [service] and [account], whatever it is. */
    fun plant(service: String, account: String, data: ByteArray): Unit = lock.withLock {
        items[service to account] = data.copyOf()
    }

    /** Removes the item; whether there was one. */
    fun remove(service: String, account: String): Boolean = lock.withLock { items.remove(service to account) != null }

    /**
     * Makes the next [add] or [update] that would have changed an item answer `errSecIO` and change
     * nothing, as a full disk would; the one after succeeds.
     */
    fun failNextWrite(): Unit = lock.withLock { failNext = true }

    /** A copy of every item, which [restore] puts back: a backup of the whole Keychain. */
    fun snapshot(): Map<Pair<String, String>, ByteArray> = lock.withLock { items.mapValues { it.value.copyOf() } }

    /** Puts back the items [snapshot] copied, and nothing else. */
    fun restore(snapshot: Map<Pair<String, String>, ByteArray>): Unit = lock.withLock {
        items.clear()
        snapshot.forEach { (key, data) -> items[key] = data.copyOf() }
    }

    /**
     * Makes every copy of the item under [service] and [account] answer `errSecDecode` until it is
     * deleted, as a Keychain that cannot decode that one item would. Whether there is one.
     */
    fun refuseReads(service: String, account: String): Boolean = lock.withLock {
        (service to account in items).also { if (it) unreadable += service to account }
    }

    private fun consumeFailure(): Boolean = failNext.also { failNext = false }
}
