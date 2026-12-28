package us.tractat.kuilt.identity

/** @suppress — sample only */
internal fun sampleSignAsDevice(graph: PersonaGraph, myKey: DidKey): List<ContextEntry>? {
    // Would what this device signs count? A key can also be the one behind a recovery passkey, so say
    // which role you mean. A device revoked by another still answers true: isValid is the host's question.
    if (!graph.hasAuthorityAsDevice(myKey)) return null
    // What the next statement signs from. It always names the inception, so its size proves nothing.
    return graph.authorityContextAsDevice(myKey)
}
