package us.tractat.kuilt.identity

/** @suppress — sample only */
internal fun samplePasskeyOffer(availability: PasskeyAvailability): String? = when (availability) {
    // Offer "protect this board with a passkey" here, and only here.
    PasskeyAvailability.Available -> null
    // Every other answer is about where the board is served, so asking again changes nothing.
    PasskeyAvailability.RpIdIsAnIpAddress -> "Serve the board under a domain name to protect it with a passkey."
    PasskeyAvailability.RpIdIsLocalhost -> "A board on this computer alone cannot hold a passkey."
    is PasskeyAvailability.PageOriginIsNotTheRpId -> "Open the board at its own address, not ${availability.pageOrigin}."
    PasskeyAvailability.InsecureContext -> "Open the board over https to protect it with a passkey."
    PasskeyAvailability.Unsupported -> "This browser has no passkeys."
}

/** @suppress — sample only */
internal fun sampleRecoveryMethods(personas: PersonaStore, persona: PersonaId): List<String> =
    // What protects the persona, as this device recorded it at the mint: for a settings screen.
    personas.recoveryMethods(persona).map { method ->
        when (method) {
            is RecordedRecovery.Passkey -> "a passkey for ${method.rpId}"
            is RecordedRecovery.P256 -> "a recovery key you wrote down"
        }
    }
