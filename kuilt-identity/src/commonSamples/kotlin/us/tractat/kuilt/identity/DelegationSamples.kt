package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey

/** @suppress — sample only */
internal suspend fun sampleReadDelegation(wire: ByteArray, person: PersonaId): Boolean {
    // The bytes an agent showed you as its authority. A pass, or anything else, decodes to null.
    val delegation = Delegation.decode(wire) ?: return false
    // Signed by its issuer's key over exactly these terms. This checks the signature alone: whether that
    // key is still valid for the person, and whether the delegation was revoked or has run out, it does not.
    if (!delegation.isSignedByIssuer()) return false
    // Whose agent it is, and whether it holds the scope this action needs. kuilt compares scopes; the app
    // decides what each one allows.
    return delegation.issuer.persona == person && DelegatedScope("board:write") in delegation.scopes
}

/** @suppress — sample only */
internal suspend fun sampleDelegate(personas: PersonaStore, me: StoredPersona, request: DelegationRequest, askThePerson: suspend (String) -> Boolean): ByteArray? {
    // The trailing lambda is the approver, the hook: an agent gets nothing until it says yes. This one asks
    // the person and grants what was asked. An approver may grant fewer scopes or a shorter time, never more.
    // Its yes lasts: the agent is renewed without asking while it wants no more, until personas.revokeAgent.
    val outcome = personas.delegate(me.key, request) { asked ->
        val question = "${asked.origin.description} asks to act for you with ${asked.scopes.map { it.value }}"
        if (askThePerson(question)) DelegationAnswer(asked.scopes, asked.notAfter) else null
    }
    return when (outcome) {
        // Signed by this device's key for the person, and kept in the store. The agent gets the bytes.
        // outcome.renewed says whether the person was asked.
        is DelegationOutcome.Delegated -> outcome.delegation.wire
        // The person said no.
        DelegationOutcome.Declined -> null
        // kuilt would not sign it: one living past Delegation.MAX_UNHEARD_LIFETIME_MILLIS, say.
        is DelegationOutcome.Refused -> null
    }
}

/** @suppress — sample only */
internal suspend fun sampleAutoMode(
    personas: PersonaStore,
    me: StoredPersona,
    request: DelegationRequest,
    autoModeIsOn: Boolean,
    until: Long,
    startedHere: LocalAttestation,
    askThePerson: DelegationApprover,
): DelegationOutcome {
    // Off unless the person turned it on, on this device. On, any program startedHere calls local acts for
    // them up to the ceiling with nobody asked: so little, and only until a set moment.
    val ceiling = DelegationAnswer(setOf(DelegatedScope("board:read")), until)
    val approver = if (autoModeIsOn) AutoMode(startedHere, ceiling, otherwise = askThePerson) else askThePerson
    // More than the ceiling, from elsewhere, or for an agent a server holds (HostHeldOrigin): the person is asked.
    return personas.delegate(me.key, request, approver = approver)
}

/** @suppress — sample only */
internal suspend fun sampleDelegationTrust(
    personas: PersonaCache,
    delegationWire: ByteArray,
    personWires: List<ByteArray>,
    agentWires: List<ByteArray>,
    agentKey: DidKey,
    now: Long,
): PersonaId? {
    // A token from an agent: the delegation, and beside it each persona's statements. agentKey is the key
    // the agent proved in this exchange (a DeviceProofGate's Proven.key, say), never one it only named.
    val delegation = Delegation.decode(delegationWire) ?: return null
    val personStatements = personWires.mapNotNull(PersonaStatement::decode)
    val agentStatements = agentWires.mapNotNull(PersonaStatement::decode)
    val presenter = GrantPresenter.PersonaKey(agentKey, delegation.subject.persona)
    // The scopes this action needs are required: kuilt checks they were delegated; the app says what they allow.
    val verdict = DelegationTrust(personas).verify(delegation, presenter, personStatements, agentStatements, setOf(DelegatedScope("board:write")), now)
    if (verdict !is DelegationVerdict.Valid) return null
    // Judging cached nothing. Pin the person, so news of a revoked device or a retirement is kept while
    // this delegation may come back.
    personas.recordDelegationFrom(verdict.person, delegation.notAfter, now)
    return verdict.person
}

/** @suppress — sample only */
internal suspend fun sampleDelegateUntilRevoked(personas: PersonaStore, me: StoredPersona, agent: PersonaId, origin: RequestOrigin): ByteArray? {
    // A delegation with no expiry, for an agent the person means to keep: the only call that signs one, and
    // still only through the approver. It counts only where the person has been heard (sampleHearRevocations).
    val request = DelegationRequest(me.id, agent, setOf(DelegatedScope("board:write")), Grant.NO_EXPIRY, origin)
    val outcome = personas.delegateUntilRevoked(me.key, request) { asked -> DelegationAnswer(asked.scopes, asked.notAfter) }
    return (outcome as? DelegationOutcome.Delegated)?.delegation?.wire
}

/** @suppress — sample only */
internal suspend fun sampleHearRevocations(personas: PersonaCache, listWire: ByteArray, personKey: DidKey, personWires: List<ByteArray>, now: Long): Boolean {
    // The person's own page sent its list over a channel on which it proved personKey (a DeviceProofGate's
    // Proven.key, say), never a key it only named.
    val person = PublishedRevocations.decode(listWire)?.issuer?.persona ?: return false
    val personStatements = personWires.mapNotNull(PersonaStatement::decode)
    // What is heard lives beside the person's entry, so let the person's device in first, as at sign-in.
    personas.merge(person, personStatements, presenterAdmitted = true, now = now)
    // Carried by the person's own key, the list makes the person heard: its long-lived delegations count
    // here from now on, and a revoked one is refused. An agent's copy still merges, but hears no one.
    return personas.hear(listWire, GrantPresenter.PersonaKey(personKey, person), personStatements) == HearOutcome.Heard
}

/** @suppress — sample only */
internal suspend fun samplePublishRevocations(personas: PersonaStore, me: StoredPersona, agent: PersonaId): ByteArray {
    // Every delegation this person gave the agent before now is void wherever this list is heard. The
    // cutoff is kept with the persona on this device, and only moves later.
    personas.revokeAgent(me.id, agent)
    // The whole list, signed by this device's key for the person. kuilt sends it nowhere: carry the bytes
    // to every server the agent acts on, after each revocation and whenever you like.
    return personas.publishRevocations(me.id, me.key).wire
}

/** @suppress — sample only */
internal suspend fun sampleHoldAgents(store: DurableStore, agentKeys: DeviceKeyStore): PersonaStore {
    // A server holding personas for agents that have no machine of their own. agentKeys is a key store for
    // agents alone, under its own name: DeviceKeyStore.platform("board-agents", directory), say, beside
    // the server's own "board". Two persona stores over one key store take each other's personas when they
    // open, and forgetPersonas in either erases the other's keys. The store key is the agents' own too.
    return PersonaStore.open(store, agentKeys, StoreKey("board.agents"))
}

/** @suppress — sample only */
internal suspend fun sampleHeldAgentMayWrite(
    agents: PersonaStore,
    people: PersonaCache,
    agent: PersonaId,
    delegationWire: ByteArray,
    personWires: List<ByteArray>,
    now: Long,
): Boolean {
    // The agent signed in with the app's own token, which told the server which held persona it is. The
    // server has that persona's key, so it is the one presenting it. One it has forgotten can do nothing.
    val held = agents.personas().find { it.id == agent } ?: return false
    val agentStatements = agents.graph(agent)?.statements ?: return false
    // What the person's page sent when it delegated: the app keeps both with the agent.
    val delegation = Delegation.decode(delegationWire) ?: return false
    val personStatements = personWires.mapNotNull(PersonaStatement::decode)
    // Asked at each action, never remembered, so a revocation the server has heard stops the next one.
    val presenter = GrantPresenter.PersonaKey(held.key.id, held.id)
    val verdict = DelegationTrust(people).verify(delegation, presenter, personStatements, agentStatements, setOf(DelegatedScope("board:write")), now)
    if (verdict !is DelegationVerdict.Valid) return false
    people.recordDelegationFrom(verdict.person, delegation.notAfter, now)
    return true
}
