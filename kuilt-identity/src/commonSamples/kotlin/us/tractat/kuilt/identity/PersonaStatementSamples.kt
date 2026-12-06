package us.tractat.kuilt.identity

/** @suppress — sample only */
internal fun sampleReadAStatement(wire: ByteArray): String {
    // Bytes from another device or a room. Anything malformed decodes to null and says nothing.
    val statement = PersonaStatement.decode(wire) as? PersonaScopedStatement ?: return "unreadable"

    // Who signed it: a device signs at its own place in its count; a recovery method keeps no count.
    val by = when (val causal = statement.causal) {
        is CausalFields.Device -> "a device, in its statement ${causal.dot.seq}"
        is CausalFields.Recovery -> "a recovery method"
    }

    // What it says. Whether it counts is the persona's graph's question, never one statement's.
    val says = when (statement) {
        is Inception -> "the persona began, with ${statement.firstKey.value}"
        is Endorsement -> "${statement.key.value} now speaks for it, as ${statement.rank}"
        is Revocation -> "${statement.key.value} no longer speaks for it"
        is Amendment -> "its recovery methods change"
        is Retirement -> "it is retired, for good"
        is Abandoned -> "a change its proposer gave up on"
    }
    return "${statement.persona.value}: $says (signed by $by)"
}
