package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.random.CryptographyRandom

/**
 * The local label a [PersonaKeyStore] keeps one persona key under: 32 lowercase hex characters from 16
 * random bytes.
 *
 * It is random, never derived from the persona: the persona's id is the hash of a statement the key
 * must sign first, so the key exists before the id does, and some stores (an Android Keystore alias)
 * cannot rename a key once it is made. A handle names a key on this device only and never leaves it.
 *
 * Two handles are equal when their [value]s are.
 *
 * @throws IllegalArgumentException when [value] is not 32 lowercase hex characters.
 * @sample us.tractat.kuilt.identity.samplePersonaKeyStore
 */
public class PersonaKeyHandle(public val value: String) {
    init {
        require(value.length == HEX_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' }) {
            "a persona key handle is $HEX_LENGTH lowercase hex characters"
        }
    }

    override fun equals(other: Any?): Boolean = other is PersonaKeyHandle && value == other.value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "PersonaKeyHandle($value)"

    internal companion object {
        private const val RANDOM_BYTES = 16
        private const val HEX_LENGTH = RANDOM_BYTES * 2

        /** A new handle from the platform's cryptographically secure random source. */
        fun random(): PersonaKeyHandle = PersonaKeyHandle(CryptographyRandom.Default.nextBytes(RANDOM_BYTES).toHexString())
    }
}

/**
 * What [PersonaDeviceKey.signNext] signed: the [layout] its `compose` returned, and the key's
 * [signature] over it. By the time this is returned, the statement is the key's stored last
 * statement, so it may leave the device.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaKeyStore
 */
public class SignedNext(layout: ByteArray, public val signature: StatementSignature) {
    private val layoutBytes: ByteArray = layout.copyOf()

    /** A copy of the signed layout. */
    public val layout: ByteArray get() = layoutBytes.copyOf()

    override fun toString(): String = "SignedNext(${layoutBytes.size} bytes, signer=${signature.signer.value})"
}

/**
 * One persona's key on this device: a [DeviceKey] that signs the persona's statements, the
 * [sealingKey] the persona's other devices can seal to, and the key's chain head, its last signed
 * statement, kept beside it.
 *
 * Every statement a device signs for a persona takes the next of its key's dots: seq 1, 2, 3, …, each
 * naming the hash of the one before as its `prev`. [signNext] is the only way to take one, so two
 * statements from one key never share a seq unless something outside the key's lock (a second process
 * on the same key, a restored backup) signs too, and then the persona sees a fork and raises an alert
 * rather than losing the key.
 *
 * **The head never rewinds without the key.** [signNext] keeps the statement as [lastSigned] in one
 * write before it returns, so a crash between signing and keeping cannot strand a `prev` nobody holds.
 * A store must also make sure nothing brings back an older head while the key stays, because the next
 * statement would then reuse a seq the persona has already seen. It does that in one of two ways:
 *
 * - the head commits in the same write as the key record, so a restore from backup rewinds key and
 *   head together or neither; or
 * - the key is made once and never rewritten, and the head is kept where no backup or transfer
 *   restores it without the key.
 *
 * A store that leaves some path open, such as a restore it does not control, names that path in its
 * own documentation. The persona sees a seq reused there as a fork and raises an alert.
 *
 * A key handed out keeps its [DeviceKey.id] after [PersonaKeyStore.forgetPersonaKey], as a forgotten
 * [DeviceKeyStore]'s key does, but [signNext] refuses from then on.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaKeyStore
 */
public interface PersonaDeviceKey : DeviceKey {
    /** The local label this key is kept under. */
    public val handle: PersonaKeyHandle

    /** The public half of this key's sealing key: a key distinct from the signing one. */
    public val sealingKey: PersonaSealingKey

    /**
     * The wire form of the last statement this key proposed through [signNext], as its `wire` built
     * it, or `null` before the first. The store keeps the bytes and never reads them.
     *
     * @throws IllegalStateException when the key's record is there and the store cannot read it, as
     *   [PersonaKeyStore.personaKey] does.
     * @throws PersonaKeyStoreUnavailableException when the store cannot reach the place it keeps its keys.
     */
    public suspend fun lastSigned(): ByteArray?

    /**
     * Signs this key's next statement and keeps it as the key's head before returning it.
     *
     * Under this key's lock, so one call at a time per key in this process:
     * 1. reads the stored head: its seq `n` and the hash of its layout, or nothing before the first;
     * 2. calls [compose] with `seq = n + 1` and `prev` that hash (`1` and `null` for the first);
     * 3. signs the layout [compose] returned, as a persona statement;
     * 4. builds the wire form with [wire] and stores it as [lastSigned], with the new seq and the
     *    layout's hash, in **one** write: the key record's, or the head's own where the key is never
     *    rewritten (see [PersonaDeviceKey]);
     * 5. returns the layout and the signature.
     *
     * If any step throws, nothing is stored, nothing is returned, and the next call composes at the
     * same seq: the statement that was signed never left the device, so reusing its seq forks nothing.
     * A throw from *outside* the store is the exception: a caller's `withTimeout`, or `withContext`'s
     * prompt cancellation, can land after the write committed. After such a throw, [lastSigned] is
     * the source of truth for whether the statement was kept.
     *
     * [compose] must put the seq and `prev` it is given into the layout as the statement's dot and
     * `prev`; the store does not read the layout to check.
     *
     * A [compose] must not call [signNext] or [PersonaKeyStore.personaKey] on its own handle. A store
     * may hold the handle's lock across [compose] for both, and the lock is not re-entrant, so the call
     * waits forever for the lock its own caller holds. The Android store's `personaKey` takes that lock.
     * On such a store a `personaKey` read may also wait behind another process's whole [signNext] on
     * the same handle.
     *
     * Nor may a [compose] call [DeviceKeyStore.deviceKey], [DeviceKeyStore.grants],
     * [DeviceKeyStore.keepGrant] or [DeviceKeyStore.forget] on the store that keeps this key.
     * [DeviceKeyStore.forget] takes each handle's lock while it holds the device key's lock, so a
     * [compose] that waits for the device key's lock while its own handle's lock is held closes a cycle
     * with a forget running at the same time, and both wait forever.
     *
     * @throws IllegalArgumentException when [compose] returns a layout that is not a persona
     *   statement's: this key signs `kuilt/persona` layouts and nothing else.
     * @throws IllegalStateException when the key has been forgotten, its record is damaged, the store
     *   cannot write, or the platform's provider cannot sign.
     * @throws PersonaKeyStoreUnavailableException when the handle's lock cannot be taken, or the place the
     *   store keeps its keys cannot be reached or listed. Nothing is stored.
     */
    public suspend fun signNext(
        compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
        wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
    ): SignedNext
}

/**
 * Where a device keeps its persona keys: one [PersonaDeviceKey] per persona and generation, each under
 * a random [PersonaKeyHandle], each with its chain head beside it.
 *
 * The store knows handles, not personas. Which persona a handle belongs to is kept elsewhere, by the
 * persona store; this store keeps a key's last statement as opaque bytes and never parses it.
 *
 * Every [DeviceKeyStore] is one, keeping its persona keys beside the device key, and
 * [DeviceKeyStore.forget] erases them with it. A platform store's are kept as well as its device key
 * is; [InMemoryDeviceKeyStore]'s forget with the process.
 *
 * Every implementation must be safe to call from many coroutines at once, on a multi-threaded
 * dispatcher. `DeviceKeyStoreConformanceSuite` from `:kuilt-conformance` checks a store's persona keys
 * through `PersonaKeyStoreConformanceSuite`, which it extends.
 *
 * **One record, or the whole store.** Two failures get two types, because they mean different things to
 * a person's personas. A record that is there and cannot be used is [IllegalStateException]: that one
 * persona is hidden. A lock the store cannot take, or a key directory (or Keychain service, or
 * database) it cannot reach or list, is [PersonaKeyStoreUnavailableException]: the store itself has
 * failed, no persona is hidden by it, and [PersonaStore.open] throws it. A key directory that
 * cannot be searched makes every record in it unreadable, so a store checks for that before it
 * blames one record. A caller's own cancellation is never reported as either.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaKeyStore
 */
public interface PersonaKeyStore {
    /**
     * A new key under a new random handle, with a new sealing key and no head. Kept before it returns.
     *
     * @throws IllegalStateException when the key cannot be made or its record cannot be written, as on a full
     *   disk. It carries the platform's own exception as the cause where there is one. No key is kept.
     * @throws PersonaKeyStoreUnavailableException when the new handle's lock cannot be taken, or the place
     *   the store keeps its keys cannot be reached or listed. No key is kept.
     */
    public suspend fun newPersonaKey(): PersonaDeviceKey

    /**
     * The key kept under [handle], or `null` when there is none.
     *
     * A record that fails its read-back (key material that does not decode, or a private half that does
     * not sign for its name) is **refused**, never replaced: a persona key cannot be minted again under
     * the same name, so a new key would be a different key. The refused record is still listed by
     * [personaKeyHandles], is left as it is, and [forgetPersonaKey] removes it.
     *
     * A store may take the handle's lock to read, so this can wait behind a [PersonaDeviceKey.signNext]
     * on the same handle, and must not be called from that handle's own `compose`.
     *
     * @throws IllegalStateException when the record kept under [handle] fails its read-back, or is
     *   there but cannot be read. It carries the platform's own exception as the cause where there is
     *   one: a file store's `IOException` for a file it may not open, say. A persona store hides the
     *   one persona whose key throws it and opens the rest; any other type stops them all.
     * @throws PersonaKeyStoreUnavailableException when the handle's lock cannot be taken, on a store that
     *   takes it to read, or the place the store keeps its keys cannot be reached. Never `null` for
     *   either: a store that cannot look does not know there is no key.
     */
    public suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey?

    /**
     * Every handle this store keeps a key under.
     *
     * @throws PersonaKeyStoreUnavailableException when the store cannot list its keys. It never answers
     *   with an empty or a short list instead.
     */
    public suspend fun personaKeyHandles(): List<PersonaKeyHandle>

    /**
     * Erases the key kept under [handle] and its head, and returns once the erase is committed. A
     * damaged record [personaKey] refuses is erased the same way. Idempotent: forgetting a handle the
     * store does not keep does nothing.
     *
     * @throws IllegalStateException when this key's record cannot be erased, though the store can be
     *   reached: a key file the file system will not delete, a key directory that takes no change, a Keychain
     *   or a Keystore that refuses the delete. It carries the platform's own exception as the cause where there is one. Part of the key
     *   may be gone already; forget the handle again to finish. It is not the store's failure below,
     *   because [PersonaStore.open] finishes the forgets a crash cut short, and one key that cannot be
     *   erased must not stop every persona opening.
     * @throws PersonaKeyStoreUnavailableException when the handle's lock cannot be taken, on a store that
     *   takes it to forget, or the place the store keeps its keys cannot be reached or listed. The key is
     *   still there.
     */
    public suspend fun forgetPersonaKey(handle: PersonaKeyHandle)
}

/**
 * A platform store's persona keys as the [DeviceKeyStore] that holds them reaches them: the
 * [PersonaKeyStore] members, and an erase of every key at once for [DeviceKeyStore.forget].
 */
internal interface PersonaKeyRecords : PersonaKeyStore {
    /**
     * Erases every persona key and head this store keeps but those under [keep], a damaged record and
     * anything a crash left for a key included, and returns once the erase is committed. It never reads
     * a record, so a record it cannot read cannot survive it; it takes each handle's lock as
     * [forgetPersonaKey] does. A medium that cannot list what it holds throws rather than erase what it
     * happened to see. A handle in [keep] it does not hold is ignored.
     */
    suspend fun forgetEveryPersonaKey(keep: Set<PersonaKeyHandle>)
}
