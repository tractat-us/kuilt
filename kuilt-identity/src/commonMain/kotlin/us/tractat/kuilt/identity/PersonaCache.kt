package us.tractat.kuilt.identity

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey

/**
 * What a host knows about other people's personas: one [PersonaGraph] per persona, kept within a
 * bound, so it can tell whether a device still speaks for the persona it says it does.
 *
 * A friend joins your room as a persona from her phone, and later from her laptop. Each device brings
 * the persona's statements with it. The host merges them here, so when her phone is lost and her
 * laptop revokes it, the host hears the revocation once and refuses the phone from then on, whichever
 * device carried the news.
 *
 * **Who gets space.** A persona is cached only once the host has admitted it or issued it a pass
 * (`admittedOrIssued` on [merge], or [recordPassIssuedTo]). Anyone can mint a persona, so a flood of
 * throwaway inceptions from joiners the host refuses buys nothing. For a persona already cached, a
 * refused joiner's revocations and retirements are still merged, with the statements they name, but
 * only those that stand: news travels with anyone, and junk travels with nobody.
 *
 * **The bound.** At most `bound` personas are kept that the host neither issued a pass to nor saw
 * retire. Past it, the one least recently admitted is evicted. Two kinds of entry are never evicted
 * and are kept beyond the bound (spec § *Rooms*):
 * - a persona the host issued a pass to, so a revocation it heard for that persona is never
 *   forgotten while the pass may still be presented;
 * - a retired persona's **tombstone**: the retirement and the statements it stands on, which
 *   replaces the rest of that persona's graph. Nothing grows on a tombstone.
 *
 * Both grow without limit by design: a host that deletes many boards keeps one tombstone each.
 *
 * **Asking about a device.** [graph]`(persona)?.`[isValid][PersonaGraph.isValid]`(key)` says whether
 * a key speaks for a persona now; it is empty once the persona retires. Do not ask
 * [PersonaGraph.hasAuthority]: that is a writer's question, and a revoked device keeps authority in
 * its own context, which is how a revoked owner revokes the thief back.
 *
 * Two ways to hold one, as with [RevocationList]. [inMemory] forgets everything with the process,
 * and writes nothing anywhere. [open] keeps the whole cache in a [DurableStore], so a restarted host
 * still knows the revocations, passes and tombstones it heard.
 *
 * Safe under a multi-threaded dispatcher: one lock guards the entries and nothing suspends while it
 * is held, and one [Mutex] serialises every change with its write, so concurrent merges lose
 * nothing and the store never ends on an older snapshot than one already written. That also means
 * merges run one at a time, signature checks included.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaCache
 */
public class PersonaCache private constructor(
    private val bound: Int,
    private val scheme: KeyScheme,
    private val keeping: Keeping,
    initialEntries: List<PersonaGraph>,
    initialIssued: Set<PersonaId>,
) {
    private val lock = reentrantLock()

    /** Every cached graph, least recently admitted first. Guarded by [lock]. */
    private val entries = LinkedHashMap<PersonaId, PersonaGraph>()

    /** The personas the host issued a pass to. Guarded by [lock]. */
    private val issued = HashSet(initialIssued)

    /** How many entries the bound has evicted, for the tests that prove it fired. Guarded by [lock]. */
    private var evicted = 0

    /** Held across a change and its write, so changes reach the store in the order they were made. */
    private val changes = Mutex()

    init {
        require(bound >= 1) { "a persona cache's bound must be at least 1, was $bound" }
        initialEntries.forEach { entries[it.persona] = it }
    }

    internal val evictions: Int get() = lock.withLock { evicted }

    /** The cached personas, least recently admitted first. */
    internal fun personas(): List<PersonaId> = lock.withLock { entries.keys.toList() }

    /**
     * Merges [statements], one persona's, into the cache, and returns what changed, or `null` when
     * nothing about that persona is cached and may not be.
     *
     * The persona is the one the first persona statement names; statements of another persona are
     * [refused][PersonaMerge.refused]. Pass [admittedOrIssued] `true` when the host admitted the
     * presenter or issued its persona a pass: then the persona is cached if it was not (its inception
     * must be among [statements]) and becomes the most recently admitted. Pass `false` for anyone
     * else, a joiner being refused included: then nothing is cached that was not, and for a cached
     * persona only its revocations and retirements that stand are merged, with the statements they
     * name from [statements]; the rest is refused.
     *
     * A persona the host issued a pass to counts as admitted whatever [admittedOrIssued] says.
     *
     * When a retirement counts, the persona's entry becomes its tombstone, which this returns as
     * [PersonaMerge.graph]; a merge into a tombstone stores nothing.
     *
     * On a cache from [open], returns only once the whole cache, this change included, is written to
     * its store; the change holds in this process before its write starts. If the write throws, so
     * does this, and what the store holds is unknown; the next change writes the whole cache again.
     * The write runs to its end even when the caller is cancelled.
     *
     * @throws IllegalStateException when the cache's [KeyScheme] cannot run on this platform at all,
     *   which is not a verdict on any signature.
     */
    public suspend fun merge(statements: Collection<PersonaStatement>, admittedOrIssued: Boolean): PersonaMerge? = changes.withLock {
        val persona = statements.firstNotNullOfOrNull { (it as? PersonaScopedStatement)?.persona } ?: return@withLock null
        val (current, cacheable) = lock.withLock { entries[persona] to (admittedOrIssued || persona in issued) }
        val merge = when {
            current != null && current.isRetired -> PersonaMerge(current, emptyList(), statements.toList(), emptyList(), 0)
            current != null && cacheable -> current.merge(statements, scheme)
            current != null -> mergeNews(current, statements, persona)
            !cacheable -> return@withLock null
            else -> start(statements, persona) ?: return@withLock null
        }
        val stored = if (merge.graph.isRetired && merge.graph !== current) tombstoneOf(merge.graph) else merge.graph
        val changed = current == null || !current.sameContentAs(stored)
        val snapshot = lock.withLock {
            if (cacheable) entries.remove(persona)
            entries[persona] = stored
            val evictedNow = evictOverBound()
            if (changed || evictedNow || cacheable) snapshot() else null
        }
        snapshot?.let { write(it) }
        PersonaMerge(stored, merge.added, merge.refused, merge.newForks, merge.discardedCoSignatures)
    }

    /** The graph cached for [persona], or `null` when none is. */
    public fun graph(persona: PersonaId): PersonaGraph? = lock.withLock { entries[persona] }

    /**
     * Records that the host issued [persona] a pass, so its entry is never evicted and a joiner
     * presenting it is cached as if admitted. The host keeps no passes ([RevocationList] keeps only
     * cutoffs), so this set of ids is what the never-evict rule reads. It only grows.
     *
     * On a cache from [open], returns once the set is written, as [merge] does.
     */
    public suspend fun recordPassIssuedTo(persona: PersonaId) {
        changes.withLock {
            val snapshot = lock.withLock { if (issued.add(persona)) snapshot() else null }
            snapshot?.let { write(it) }
        }
    }

    /** Whether the cached graph for [persona] is retired: its tombstone is here. `false` when none is cached. */
    public fun isRetired(persona: PersonaId): Boolean = graph(persona)?.isRetired == true

    /** A new entry for [persona], from the inception among [statements], with the rest merged in. */
    private suspend fun start(statements: Collection<PersonaStatement>, persona: PersonaId): PersonaMerge? {
        val inceptions = statements.filterIsInstance<Inception>().filter { it.persona == persona }
        val empty = inceptions.firstNotNullOfOrNull { PersonaGraph.of(it, scheme) } ?: return null
        val merge = empty.merge(statements, scheme)
        val inception = empty.statements.single()
        val added = (merge.added + inception).sortedBy { it.hash }
        return PersonaMerge(merge.graph, added, merge.refused, merge.newForks, merge.discardedCoSignatures)
    }

    /**
     * [current] with the revocations and retirements among [statements] that stand, each with the
     * statements its context names from [statements]. What does not stand is refused, as is every
     * other statement: a refused joiner's news, never its junk.
     */
    private suspend fun mergeNews(current: PersonaGraph, statements: Collection<PersonaStatement>, persona: PersonaId): PersonaMerge {
        val own = statements.ofPersona(persona)
        val offered = closure(own.filter { it is Revocation || it is Retirement }, own)
        val tentative = current.merge(offered, scheme)
        val counted = tentative.graph.counted
        val standing = tentative.added.filter { (it is Revocation || it is Retirement) && it.hash in counted }
        val kept = closure(standing, offered).map { it.hash }.toSet()
        val merge = if (kept == offered.map { it.hash }.toSet()) tentative else current.merge(offered.filter { it.hash in kept }, scheme)
        val refused = statements.filter { it !is PersonaScopedStatement || it.hash !in kept }
        return PersonaMerge(merge.graph, merge.added, refused, merge.newForks, merge.discardedCoSignatures)
    }

    /**
     * The tombstone of [graph], a retired persona: its inception, the retirement that counts with the
     * smallest hash, and every statement that retirement names, directly or through what it names.
     * A retirement stands in its own context, so the tombstone is retired too; should it somehow not
     * be, the whole graph is kept rather than forgetting the retirement.
     */
    private suspend fun tombstoneOf(graph: PersonaGraph): PersonaGraph {
        val counted = graph.counted
        val retirement = graph.statements.filter { it is Retirement && it.hash in counted }.minByOrNull { it.hash } ?: return graph
        val inception = graph.statements.filterIsInstance<Inception>().single()
        val path = closure(listOf(retirement), graph.statements)
        val tomb = PersonaGraph.of(inception, scheme)?.merge(path, scheme)?.graph ?: return graph
        return if (tomb.isRetired) tomb else graph
    }

    /**
     * Drops the least recently admitted entries that are neither issued a pass nor retired until at
     * most [bound] remain. Under [lock]. Whether it evicted any.
     */
    private fun evictOverBound(): Boolean {
        val evictable = entries.entries.filter { (persona, graph) -> persona !in issued && !graph.isRetired }.map { it.key }
        val excess = evictable.size - bound
        if (excess <= 0) return false
        evictable.take(excess).forEach { entries.remove(it) }
        evicted += excess
        return true
    }

    /** The whole cache as [PersonaCacheLayout] writes it. Under [lock]. */
    private fun snapshot(): ByteArray = PersonaCacheLayout.encode(
        issued,
        entries.values.map { graph ->
            val (inception, rest) = graph.statements.partition { it is Inception }
            (inception + rest + graph.held).map { it.wire }
        },
    )

    private suspend fun write(snapshot: ByteArray) {
        when (keeping) {
            Keeping.InMemory -> Unit
            // Shielded, so cancelling a change cannot release `changes` while its write is still in
            // flight, which would let the next change's newer snapshot be overwritten by this one.
            is Keeping.InStore -> withContext(NonCancellable) { keeping.store.write(keeping.key, snapshot) }
        }
    }

    /** Where a cache is kept beyond its own memory. */
    private sealed interface Keeping {
        data object InMemory : Keeping

        class InStore(val store: DurableStore, val key: StoreKey) : Keeping
    }

    public companion object {
        /** The key [open] keeps the cache under unless told otherwise. */
        public val DEFAULT_STORE_KEY: StoreKey = StoreKey("kuilt.identity.persona-cache")

        /**
         * An empty cache held in memory, keeping at most [bound] personas beyond the ones it never
         * evicts, checking signatures in [scheme]. It forgets everything when the process ends and
         * writes nothing anywhere.
         *
         * @throws IllegalArgumentException when [bound] is less than 1.
         */
        public fun inMemory(bound: Int, scheme: KeyScheme): PersonaCache =
            PersonaCache(bound, scheme, Keeping.InMemory, emptyList(), emptySet())

        /**
         * The cache kept in [store] under [key], with every persona it held when the host last wrote
         * it, each statement's signature checked again in [scheme]. Each change writes the whole cache
         * back before returning. Open one cache per store key per process.
         *
         * Nothing under [key] opens an empty cache. That is also what a lost store looks like, and it
         * forgets every revocation and tombstone the host heard.
         *
         * @throws IllegalArgumentException when [bound] is less than 1.
         * @throws IllegalStateException naming [key] when the bytes there are not a persona cache, or
         *   name a statement that no longer checks out in [scheme]. Opening a damaged cache as empty
         *   would forget every revocation without a word, so it does not; the bytes are left as they are.
         * @throws Exception whatever [DurableStore.read] throws, unchanged.
         */
        public suspend fun open(store: DurableStore, bound: Int, scheme: KeyScheme, key: StoreKey = DEFAULT_STORE_KEY): PersonaCache {
            require(bound >= 1) { "a persona cache's bound must be at least 1, was $bound" }
            val bytes = store.read(key) ?: return PersonaCache(bound, scheme, Keeping.InStore(store, key), emptyList(), emptySet())
            fun damaged(why: String): Nothing = throw IllegalStateException(
                "the ${bytes.size} bytes under store key \"${key.name}\" are not a persona cache ($why); " +
                    "refusing to open it as empty, which would forget every revocation and tombstone it holds",
            )
            val (issued, wires) = PersonaCacheLayout.decode(bytes) ?: damaged("unreadable layout")
            val graphs = wires.map { entry ->
                val statements = entry.map { PersonaStatement.decode(it) ?: damaged("a statement does not decode") }
                val inception = statements.firstOrNull() as? Inception ?: damaged("an entry does not start with its inception")
                val graph = PersonaGraph.of(inception, scheme) ?: damaged("an inception no longer checks out")
                val merged = graph.merge(statements.drop(1), scheme)
                if (merged.refused.isNotEmpty()) damaged("a stored statement no longer checks out")
                merged.graph
            }
            if (graphs.map { it.persona }.toSet().size != graphs.size) damaged("a persona is stored twice")
            return PersonaCache(bound, scheme, Keeping.InStore(store, key), graphs, issued)
        }
    }
}

/** The statements among [this] about [persona]. */
private fun Collection<PersonaStatement>.ofPersona(persona: PersonaId): List<PersonaScopedStatement> =
    mapNotNull { (it as? PersonaScopedStatement)?.takeIf { s -> s.persona == persona } }

/**
 * [seeds] and every statement in [available] they name, by context or `prev`, directly or through
 * what they name, each copy of a named hash included.
 */
private fun closure(seeds: Collection<PersonaStatement>, available: Collection<PersonaStatement>): List<PersonaStatement> {
    val byHash = available.groupBy { it.hash }
    val wanted = LinkedHashSet<StatementHash>()
    val queue = ArrayDeque(seeds.mapNotNull { it as? PersonaScopedStatement })
    val out = ArrayList<PersonaStatement>()
    out += seeds
    seeds.forEach { wanted += it.hash }
    while (queue.isNotEmpty()) {
        val s = queue.removeFirst()
        val causal = s.causal
        val named = causal.context.map { it.hash } + listOfNotNull((causal as? CausalFields.Device)?.prev)
        for (hash in named) {
            if (!wanted.add(hash)) continue
            val copies = byHash[hash].orEmpty()
            out += copies
            copies.firstNotNullOfOrNull { it as? PersonaScopedStatement }?.let(queue::addLast)
        }
    }
    return out
}

/** Whether [this] and [other] store the same bytes: the same statements and held statements. */
private fun PersonaGraph.sameContentAs(other: PersonaGraph): Boolean {
    fun wires(g: PersonaGraph) = (g.statements + g.held).map { it.wire.toHexString() }
    return wires(this) == wires(other)
}
