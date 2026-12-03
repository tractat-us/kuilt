package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey

/** Skeleton: the API of task 2.5 with no behaviour yet. */
public class PersonaCache private constructor() {
    internal val evictions: Int get() = 0

    internal fun personas(): List<PersonaId> = emptyList()

    public suspend fun merge(statements: Collection<PersonaStatement>, admittedOrIssued: Boolean): PersonaMerge? = null

    public fun graph(persona: PersonaId): PersonaGraph? = null

    public suspend fun recordPassIssuedTo(persona: PersonaId) {}

    public fun isRetired(persona: PersonaId): Boolean = false

    public companion object {
        public val DEFAULT_STORE_KEY: StoreKey = StoreKey("kuilt.identity.personas")

        public fun inMemory(bound: Int, scheme: KeyScheme): PersonaCache = PersonaCache()

        public suspend fun open(store: DurableStore, bound: Int, scheme: KeyScheme, key: StoreKey = DEFAULT_STORE_KEY): PersonaCache = PersonaCache()
    }
}
