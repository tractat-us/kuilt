package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore

/** @suppress — sample only */
internal suspend fun samplePersonaCache(store: DurableStore, persona: PersonaId, presented: List<ByteArray>, key: DidKey, admitted: Boolean, now: Long, passNotAfter: Long): Boolean {
    // One cache per host, kept across restarts; at most 500 personas beyond the ones it never evicts.
    val cache = PersonaCache.open(store, bound = 500, KeyScheme.P256)

    // A joiner presents the persona it acts as and its statements. Admitted, they are cached; refused,
    // only the revocations and retirements that stand reach a persona already cached.
    cache.merge(persona, presented.mapNotNull { PersonaStatement.decode(it) }, presenterAdmitted = admitted, now = now)

    // A pass you issue the persona pins its entry until the pass runs out (its Grant.notAfter), so
    // news of the persona is kept while the pass may come back. `now` is the clock you judge passes by.
    if (admitted) cache.recordPassIssuedTo(persona, passNotAfter)

    // Does this key speak for the persona now? Ask isValid, never hasAuthority, a writer's question.
    return cache.graph(persona)?.isValid(key) == true
}
