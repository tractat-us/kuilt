package us.tractat.kuilt.identity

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
    // The trailing lambda is the approver, the hook: kuilt signs nothing until it says yes. This one asks
    // the person every time and grants what was asked. An approver may grant fewer scopes or a shorter
    // time, never more.
    val outcome = personas.delegate(me.key, request) { asked ->
        val question = "${asked.origin.description} asks to act for you with ${asked.scopes.map { it.value }}"
        if (askThePerson(question)) DelegationAnswer(asked.scopes, asked.notAfter) else null
    }
    return when (outcome) {
        // Signed by this device's key for the person, and kept in the store. The agent gets the bytes.
        is DelegationOutcome.Delegated -> outcome.delegation.wire
        // The person said no.
        DelegationOutcome.Declined -> null
        // kuilt would not sign it: one living past Delegation.MAX_UNHEARD_LIFETIME_MILLIS, say.
        is DelegationOutcome.Refused -> null
    }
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
internal suspend fun samplePublishRevocations(personas: PersonaStore, me: StoredPersona, agent: PersonaId): ByteArray {
    // Every delegation this person gave the agent before now is void wherever this list is heard. The
    // cutoff is kept with the persona on this device, and only moves later.
    personas.revokeAgent(me.id, agent)
    // The whole list, signed by this device's key for the person. kuilt sends it nowhere: carry the bytes
    // to every server the agent acts on, after each revocation and whenever you like.
    return personas.publishRevocations(me.id, me.key).wire
}
