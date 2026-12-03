package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.random.Random

/**
 * One persona this device holds: its [id], the [key] this device speaks for it with, that key's
 * [generation] on this device, and the [localDeviceId] the device sends as this persona.
 *
 * [generation] counts this device's keys for the persona, from 1: a device whose key was revoked and
 * that was endorsed again with a new key holds the new one at the next generation.
 *
 * [localDeviceId] is 32 lowercase hex characters from 16 random bytes, made when this device first
 * held the persona and kept for every generation after. It never derives from the persona's id, its
 * keys or any other persona's id, so two personas on one device send two unrelated ids (spec Decided
 * 16). A device that forgets the persona forgets it.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaStore
 */
public class StoredPersona internal constructor(
    /** The persona. */
    public val id: PersonaId,
    /** This device's key for [id], at [generation]. */
    public val key: PersonaDeviceKey,
    /** Which of this device's keys for [id] [key] is: 1 for the first. */
    public val generation: Int,
    /** The device id this device sends as [id]: random, per persona, and kept across generations. */
    public val localDeviceId: String,
) {
    override fun toString(): String = "StoredPersona(${id.value}, generation $generation, key ${key.id.value})"
}

/**
 * This device's personas: which persona each of its persona keys belongs to, each persona's graph,
 * and the device id it sends as each.
 *
 * The device's [DeviceKeyStore] keeps the persona keys under random handles and knows nothing of
 * personas. This store maps handles to personas and keeps each persona's [PersonaGraph], in a [DurableStore]. [mint] makes
 * a new persona, [adopt] takes a key another device endorsed, [merge] takes in statements, and
 * [graph] reads them back.
 *
 * **Nothing is deleted because it is missing.** A key handle no persona names is [pending], never
 * erased on absence: an iOS reinstall keeps the Keychain and loses the files, and a key store that
 * lists short omits keys it still holds. [open] binds such a handle back to a persona when the key's
 * last statement says which, and [reclaimPending] is the only call here that erases a key.
 *
 * **A failed write changes nothing.** Every change is written to the durable store whole before it
 * is visible here, so when the write throws the store reads as it did, and calling again redoes the
 * whole change.
 *
 * **A key's last statement is the source of truth for what it signed.** When a write to a persona
 * throws from outside the key store (a caller's `withTimeout`, say) after the key kept its statement,
 * this store may not have recorded it. [open] merges every bound key's
 * [lastSigned][PersonaDeviceKey.lastSigned] into its persona's graph, and binds a key whose last
 * statement is an inception as that persona.
 *
 * Safe under a multi-threaded dispatcher. Changes are serialised by a `Mutex` held across the
 * durable write, and published through an atomic reference, so reads take no lock. No lock is held
 * while this store calls into the key store, so none of its methods may be called from a
 * [PersonaDeviceKey.signNext] `compose`.
 *
 * Open one store per durable key per process.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaStore
 */
public class PersonaStore private constructor(
    private val store: DurableStore,
    private val storeKey: StoreKey,
    private val keys: DeviceKeyStore,
    private val scheme: KeyScheme,
    initial: State,
) {
    private val state = atomic(initial)

    /** Held across each change's computation, its durable write and its publication. */
    private val writes = Mutex()

    /** Guards [busy]; never held across a suspension. */
    private val busyLock = reentrantLock()

    /** Handles a [mint], [adopt] or [reclaimPending] is working on: never pending, never reclaimed. */
    private val busy = HashSet<PersonaKeyHandle>()

    /**
     * A new persona, with a new key on this device as its first key, committing to the recovery
     * method each of [recovery] gives: [incept] on a key from [keys].
     *
     * The key is made first, then the inception is signed through it (so the inception is the key's
     * head), and then the persona is written here with a new random [StoredPersona.localDeviceId]. If
     * that last write fails, this throws and the persona is not here; its key is [pending] until the
     * next [open] binds it from the inception it holds.
     *
     * [random] draws the inception's salt; pass a cryptographically secure source outside a test.
     *
     * @throws IllegalArgumentException as [incept] does.
     * @throws IllegalStateException as [incept] does, or when this store cannot be written.
     */
    public suspend fun mint(random: Random, recovery: List<RecoveryKeySource> = emptyList()): StoredPersona {
        val key = keys.newPersonaKey()
        return holding(key.handle) {
            val graph = incept(key, recovery, random, scheme)
            change { current ->
                val entry = Entry(graph, newLocalDeviceId(), Generation(key.handle, 1), former = emptyList())
                current.with(entry, key) to entry.stored(key)
            }
        }
    }

    /** Every persona this device holds whose current key reads back, in id order. */
    public fun personas(): List<StoredPersona> = state.value.let { s ->
        s.entries.values.mapNotNull { entry -> s.keys[entry.current.handle]?.let { entry.stored(it) } }
    }

    /** [persona]'s graph as this device holds it, or `null` for a persona it does not hold. */
    public fun graph(persona: PersonaId): PersonaGraph? = state.value.entries[persona]?.graph

    /**
     * Takes [statements] into [persona]'s graph, as [PersonaGraph.merge] does, and keeps the result
     * before returning it. Merge what a write to the persona returns here, and what other devices send.
     *
     * When the persona is retired after the merge, every pass naming it or one of its keys is erased
     * from the key store ([DeviceKeyStore.forgetGrants]), since a retirement voids them all. The erase follows the write
     * here, so a crash between the two leaves the passes until the next [open], which erases them.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException when [scheme][KeyScheme] cannot run, or this store cannot be written.
     * @throws Exception whatever [DeviceKeyStore.forgetGrants] throws, unchanged, after the merge is kept.
     */
    public suspend fun merge(persona: PersonaId, statements: Collection<PersonaStatement>): PersonaMerge {
        val merged = change { current ->
            val entry = requireNotNull(current.entries[persona]) { "this device does not hold persona ${persona.value}" }
            val merged = entry.graph.merge(statements, scheme)
            current.with(entry.withGraph(merged.graph)) to merged
        }
        if (merged.graph.isRetired) keys.forgetGrants(persona, state.value.keysOf(persona))
        return merged
    }

    /**
     * Holds [key] as this device's key for [graph]'s persona, once another device has endorsed it:
     * the persona's first generation here when this device did not hold it, the next when it did, and
     * the same [StoredPersona.localDeviceId] either way. [graph] is merged into the one held here first.
     *
     * Answers `null`, and keeps nothing, when [key] does not speak for the persona in the merged graph
     * ([PersonaGraph.isValid]): its endorsement has not arrived yet, or it was revoked.
     *
     * @throws IllegalArgumentException when [key] is not one of this store's keys, is bound to another
     *   persona, or last signed a statement about another persona.
     * @throws IllegalStateException when [key] is being minted, adopted or reclaimed at the same time,
     *   cannot be read, or this store cannot be written.
     */
    public suspend fun adopt(key: PersonaDeviceKey, graph: PersonaGraph): StoredPersona? = holding(key.handle) {
        val held = requireNotNull(keys.personaKey(key.handle)) { "persona key ${key.handle.value} is not one of this store's keys" }
        val head = held.lastSigned()?.let { PersonaStatement.decode(it) as? PersonaScopedStatement }
        require(head == null || head.persona == graph.persona) {
            "persona key ${key.handle.value} last signed for ${head?.persona?.value}, not ${graph.persona.value}"
        }
        change { current ->
            val owner = current.ownerOf(key.handle)
            require(owner == null || owner == graph.persona) { "persona key ${key.handle.value} is bound to ${owner?.value}" }
            val entry = current.entries[graph.persona]
            val merged = entry?.graph?.merge(graph.statements + graph.held, scheme)?.graph ?: graph
            if (!merged.isValid(held.id)) return@change current to null
            val next = when {
                entry == null -> Entry(merged, newLocalDeviceId(), Generation(key.handle, 1), former = emptyList())
                entry.current.handle == key.handle -> entry.withGraph(merged)
                else -> Entry(
                    merged,
                    entry.localDeviceId,
                    Generation(key.handle, entry.current.generation + 1),
                    former = (entry.former + entry.current.handle - key.handle).distinct(),
                )
            }
            current.with(next, held) to next.stored(held)
        }
    }

    /**
     * The handles [keys] lists that no persona here names and no call here is working on: keys from a
     * [mint] whose last write failed, keys made for an [adopt] not yet called, and keys a reinstall
     * left behind whose last statement says nothing this store can bind them by.
     *
     * Each stays until the app, after its own check, calls [reclaimPending].
     */
    public suspend fun pending(): List<PersonaKeyHandle> {
        val listed = keys.personaKeyHandles()
        val bound = state.value.boundHandles()
        val working = busyLock.withLock { busy.toSet() }
        return listed.filter { it !in bound && it !in working }
    }

    /**
     * Erases the key under [handle], with its head, from [keys]: the only way this store deletes a
     * key. Call it on a [pending] handle once the app has checked it holds nothing to keep.
     *
     * @throws IllegalArgumentException when a persona here names [handle].
     * @throws IllegalStateException when a [mint], [adopt] or another reclaim is working on [handle].
     */
    public suspend fun reclaimPending(handle: PersonaKeyHandle): Unit = holding(handle) {
        val owner = state.value.ownerOf(handle)
        require(owner == null) { "persona key ${handle.value} is bound to ${owner?.value}; it is not pending" }
        keys.forgetPersonaKey(handle)
    }

    override fun toString(): String = "PersonaStore(${state.value.entries.size} personas)"

    /**
     * Runs [block] with [handle] marked busy, so no other mint, adopt or reclaim touches it meanwhile.
     *
     * @throws IllegalStateException when another call already holds it.
     */
    private suspend fun <T> holding(handle: PersonaKeyHandle, block: suspend () -> T): T {
        busyLock.withLock { check(busy.add(handle)) { "persona key ${handle.value} is being minted, adopted or reclaimed already" } }
        try {
            return block()
        } finally {
            busyLock.withLock { busy.remove(handle) }
        }
    }

    /**
     * Computes the next state from the current one with [compute], writes it to the durable store, and
     * only then publishes it, all under [writes]. A write that throws publishes nothing.
     *
     * The write and the publication are shielded together: a cancelled caller cannot release [writes]
     * while its write may still commit, and a write that commits is never left unpublished.
     */
    private suspend fun <T> change(compute: suspend (State) -> Pair<State, T>): T = writes.withLock {
        val current = state.value
        val (next, result) = compute(current)
        if (next !== current) {
            withContext(NonCancellable) {
                store.write(storeKey, next.encode())
                state.value = next
            }
        }
        result
    }

    /** One generation of this device's key for a persona. */
    internal class Generation(val handle: PersonaKeyHandle, val generation: Int)

    /** One persona as held: its graph, its local device id, its current key and the handles before it. */
    internal class Entry(
        val graph: PersonaGraph,
        val localDeviceId: String,
        val current: Generation,
        val former: List<PersonaKeyHandle>,
    ) {
        val persona: PersonaId get() = graph.persona

        val handles: List<PersonaKeyHandle> get() = former + current.handle

        fun withGraph(graph: PersonaGraph): Entry = Entry(graph, localDeviceId, current, former)

        fun stored(key: PersonaDeviceKey): StoredPersona = StoredPersona(persona, key, current.generation, localDeviceId)

        fun record(): PersonaStoreLayout.Record = PersonaStoreLayout.Record(
            localDeviceId,
            current.handle,
            current.generation,
            former,
            graph.statements.map { it as PersonaScopedStatement },
            graph.held.map { it as PersonaScopedStatement },
        )
    }

    /**
     * Everything this store holds, immutable: the personas by id, in id order, and the current keys
     * that read back, by handle. A current key that did not read back at [open] is absent from [keys],
     * and its persona from [personas].
     */
    internal class State(val entries: Map<PersonaId, Entry>, val keys: Map<PersonaKeyHandle, PersonaDeviceKey>) {
        fun with(entry: Entry, key: PersonaDeviceKey? = null): State {
            val all = (entries + (entry.persona to entry)).toList().sortedBy { it.first.value }.toMap()
            val heldKeys = if (key == null) keys else keys + (key.handle to key)
            return State(all, heldKeys)
        }

        fun ownerOf(handle: PersonaKeyHandle): PersonaId? = entries.values.firstOrNull { handle in it.handles }?.persona

        fun boundHandles(): Set<PersonaKeyHandle> = entries.values.flatMap { it.handles }.toSet()

        /**
         * Every device key [persona] has had: the first key and each key endorsed, as its graph holds
         * them (held statements included), with this device's keys for it that read back. The keys a
         * retired persona's passes can name ([DeviceKeyStore.forgetGrants]). Empty for a persona not held.
         */
        fun keysOf(persona: PersonaId): Set<DidKey> {
            val entry = entries[persona] ?: return emptySet()
            val named = (entry.graph.statements + entry.graph.held).mapNotNull {
                when (it) {
                    is Inception -> it.firstKey
                    is Endorsement -> it.key
                    else -> null
                }
            }
            return (named + entry.handles.mapNotNull { keys[it]?.id }).toSet()
        }

        fun encode(): ByteArray = PersonaStoreLayout.encode(entries.values.map { it.record() })
    }

    public companion object {
        /** The key [open] keeps the store under unless told otherwise. */
        public val DEFAULT_STORE_KEY: StoreKey = StoreKey("kuilt.identity.personas")

        /**
         * The personas kept in [store] under [key], with their keys in [keys], their statements
         * checked in [scheme].
         *
         * Opening also catches up with what the keys signed: each bound key's last statement is merged
         * into its persona's graph, and a key no persona names is bound when its last statement is an
         * inception it signed (a new persona) or a statement it signed about a persona held here
         * (another of that persona's keys). Every other such key is [pending]. A key that does not read
         * back is left as it is: one damaged record hides only its own persona. Every pass naming a
         * retired persona or one of its keys is erased from [keys] ([DeviceKeyStore.forgetGrants]), finishing a [merge] a
         * crash cut short.
         *
         * @throws IllegalStateException naming [key] when the bytes there are not a persona store, or
         *   their statements do not check out in [scheme]. They are left as they are: opening a damaged
         *   store as empty would lose every persona on the device.
         * @throws Exception whatever [DurableStore.read], [DeviceKeyStore.personaKeyHandles] or
         *   [DeviceKeyStore.forgetGrants] throws, unchanged.
         */
        public suspend fun open(
            store: DurableStore,
            keys: DeviceKeyStore,
            scheme: KeyScheme,
            key: StoreKey = DEFAULT_STORE_KEY,
        ): PersonaStore {
            val bytes = store.read(key)
            val records = if (bytes == null) {
                emptyList()
            } else {
                checkNotNull(PersonaStoreLayout.decode(bytes)) {
                    "the ${bytes.size} bytes under store key \"${key.name}\" are not a persona store; " +
                        "refusing to open it as empty, which would lose every persona on this device"
                }
            }
            val entries = LinkedHashMap<PersonaId, Entry>()
            for (record in records) {
                val graph = rebuild(record, scheme) ?: throw IllegalStateException(
                    "the persona store under store key \"${key.name}\" holds statements of ${record.persona.value} " +
                        "that do not check out in $scheme; refusing to open it",
                )
                entries[graph.persona] = Entry(graph, record.localDeviceId, Generation(record.current, record.generation), record.former)
            }
            val opened = Opening(entries, keys, scheme)
            opened.catchUp()
            val state = opened.state()
            if (bytes == null && state.entries.isEmpty()) return PersonaStore(store, key, keys, scheme, state)
            val encoded = state.encode()
            if (bytes == null || !encoded.contentEquals(bytes)) store.write(key, encoded)
            // A merge that retired a persona erases its passes after its write; finish one a crash cut short.
            state.entries.values.filter { it.graph.isRetired }.forEach { keys.forgetGrants(it.persona, state.keysOf(it.persona)) }
            return PersonaStore(store, key, keys, scheme, state)
        }

        /** [record]'s graph, or `null` when its statements do not all check out in [scheme]. */
        private suspend fun rebuild(record: PersonaStoreLayout.Record, scheme: KeyScheme): PersonaGraph? {
            val inception = record.judged.filterIsInstance<Inception>().single()
            val graph = PersonaGraph.of(inception, scheme) ?: return null
            val merge = graph.merge(record.judged.filter { it !== inception } + record.held, scheme)
            return merge.graph.takeIf { merge.refused.isEmpty() && it.statements.size == record.judged.size && it.held.size == record.held.size }
        }

        private fun newLocalDeviceId(): String = CryptographyRandom.Default.nextBytes(LOCAL_DEVICE_ID_BYTES).toHexString()

        private const val LOCAL_DEVICE_ID_BYTES = 16
    }

    /** [open]'s catch-up with the key store, over the entries it read. */
    private class Opening(
        private val entries: LinkedHashMap<PersonaId, Entry>,
        private val keys: DeviceKeyStore,
        private val scheme: KeyScheme,
    ) {
        private val readable = HashMap<PersonaKeyHandle, PersonaDeviceKey>()

        /** Handles whose record threw on read: damaged, or a store that could not read it just now. */
        private val unreadable = HashSet<PersonaKeyHandle>()

        suspend fun catchUp() {
            for (entry in entries.values.toList()) {
                for (handle in entry.handles) {
                    val key = readKey(handle) ?: continue
                    if (handle == entry.current.handle) readable[handle] = key
                    val head = readHead(key) ?: continue
                    if (head.persona == entry.persona && head.proposer == key.id) mergeInto(entry.persona, head)
                }
            }
            val bound = entries.values.flatMap { it.handles }.toSet()
            val unbound = keys.personaKeyHandles().filter { it !in bound }
                .mapNotNull { handle -> readKey(handle)?.let { key -> readHead(key)?.let { key to it } } }
                .filter { (key, head) -> head.proposer == key.id }
            // Inceptions first, so a key that signed for a persona another unbound key incepted binds too.
            for ((key, head) in unbound.sortedBy { (_, head) -> if (head is Inception) 0 else 1 }) {
                val entry = entries[head.persona]
                when {
                    entry != null -> claim(entry, key, head)
                    head is Inception -> PersonaGraph.of(head, scheme)?.let { graph ->
                        entries[graph.persona] = Entry(graph, newLocalDeviceId(), Generation(key.handle, 1), former = emptyList())
                        readable[key.handle] = key
                    }
                }
            }
        }

        fun state(): State = State(entries.toList().sortedBy { it.first.value }.toMap(), readable.toMap())

        /**
         * Binds [key], whose last statement [head] is about [entry]'s persona, to it: as the current
         * key at the next generation when it speaks for the persona and the current key does not, and
         * as a former key otherwise. Either way it is no longer pending, and its head is merged.
         *
         * A current key whose record threw on read is never replaced here: a store that could not
         * read it just now (a locked Keychain) would otherwise demote a good key for good. Such a
         * found key is kept as a former one, and [PersonaStore.adopt] makes it current if the app asks.
         */
        private suspend fun claim(entry: Entry, key: PersonaDeviceKey, head: PersonaScopedStatement) {
            mergeInto(entry.persona, head)
            val merged = entries.getValue(entry.persona)
            val currentKey = readable[merged.current.handle]
            val currentSpeaks = currentKey != null && merged.graph.isValid(currentKey.id)
            val promote = merged.graph.isValid(key.id) && merged.current.handle !in unreadable && !currentSpeaks
            entries[entry.persona] = if (promote) {
                readable[key.handle] = key
                readable.remove(merged.current.handle)
                Entry(merged.graph, merged.localDeviceId, Generation(key.handle, merged.current.generation + 1), merged.former + merged.current.handle)
            } else {
                Entry(merged.graph, merged.localDeviceId, merged.current, merged.former + key.handle)
            }
        }

        private suspend fun mergeInto(persona: PersonaId, statement: PersonaStatement) {
            val entry = entries.getValue(persona)
            entries[persona] = entry.withGraph(entry.graph.merge(listOf(statement), scheme).graph)
        }

        /** The key under [handle], or `null` when it is missing or does not read back: isolated per handle. */
        private suspend fun readKey(handle: PersonaKeyHandle): PersonaDeviceKey? = try {
            keys.personaKey(handle)
        } catch (_: IllegalStateException) {
            // A damaged record hides its own persona and nothing else; it stays as it is.
            currentCoroutineContext().ensureActive()
            unreadable += handle
            null
        }

        /** [key]'s last statement, or `null` when it has none, it does not decode, or it cannot be read. */
        private suspend fun readHead(key: PersonaDeviceKey): PersonaScopedStatement? = try {
            key.lastSigned()?.let { PersonaStatement.decode(it) as? PersonaScopedStatement }
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }
}
