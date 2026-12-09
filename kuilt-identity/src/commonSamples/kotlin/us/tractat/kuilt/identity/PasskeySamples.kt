package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore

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

/** @suppress — sample only */
internal suspend fun sampleAndroidPasskeyOrigins(
    platformStore: DeviceKeyStore,
    durable: DurableStore,
    releaseCertSha256: ByteArray,
    debugCertSha256: ByteArray,
): PersonaCache {
    // An Android app's passkey signs from "android:apk-key-hash:<its signing cert's SHA-256>", never
    // from https://<rpId>. List one origin per certificate the app ships with, release and debug.
    val origins = setOf(PasskeyOrigin.androidApp(releaseCertSha256), PasskeyOrigin.androidApp(debugCertSha256))

    // Set the list once, on the key store, and use this store everywhere: the persona store, the
    // device-proof gate and every room built on it accept those origins.
    val keys = platformStore.acceptingPasskeyOrigins(origins)

    // A host builds its persona cache from the same store. A room refuses to start beside a cache that
    // judges passkeys by another list.
    return PersonaCache.open(durable, bound = 500, keys)
}
