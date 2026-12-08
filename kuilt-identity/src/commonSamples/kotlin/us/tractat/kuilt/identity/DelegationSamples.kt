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
