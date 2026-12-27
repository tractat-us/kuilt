package us.tractat.kuilt.identity

import us.tractat.kuilt.store.InMemoryDurableStore
import kotlin.random.Random

/** A way a host's own personas and the agents it holds got into each other's store. */
internal enum class HeldAgentMix { OwnListsAnAgent, AgentsListTheHosts, OwnForgetHurtAnAgent, AgentsForgetHurtTheHost }

/**
 * Every way a host's own persona store and its held agents' store failed to stay apart, opened as the
 * host opens them: over one durable store, under two store keys, with keys from [ownKeys] and
 * [agentKeys], each called afresh at every open as a restart would. Empty when the two are apart.
 *
 * Each platform's key store runs this over two of its names, so the recipe's "a key store under its own
 * name" is checked where the names are read. [HostHeldAgentTest] runs it over one key store for both
 * and expects every entry, which is the control that each can be reported.
 */
internal suspend fun heldAgentMixes(ownKeys: () -> DeviceKeyStore, agentKeys: () -> DeviceKeyStore): Set<HeldAgentMix> {
    val durable = InMemoryDurableStore()
    suspend fun own() = PersonaStore.open(durable, ownKeys())
    suspend fun agents() = sampleHoldAgents(durable, agentKeys())
    val host = own().mint(Random(1)).id
    val agent = agents().mint(Random(2)).id
    val mixes = LinkedHashSet<HeldAgentMix>()
    // Agents first: a store that took the other's persona keeps it, whichever opens next.
    if (host in agents().personas().map { it.id }) mixes += HeldAgentMix.AgentsListTheHosts
    if (agent in own().personas().map { it.id }) mixes += HeldAgentMix.OwnListsAnAgent
    own().forgetPersonas()
    if (!agents().signsAs(agent)) mixes += HeldAgentMix.OwnForgetHurtAnAgent
    val hostAgain = own().mint(Random(3)).id
    agents().forgetPersonas()
    if (!own().signsAs(hostAgain)) mixes += HeldAgentMix.AgentsForgetHurtTheHost
    return mixes
}

/** Whether this store holds [persona] with a key that still signs for it. */
private suspend fun PersonaStore.signsAs(persona: PersonaId): Boolean {
    val held = personas().find { it.id == persona } ?: return false
    return publishRevocations(persona, held.key).isSignedByIssuer()
}
