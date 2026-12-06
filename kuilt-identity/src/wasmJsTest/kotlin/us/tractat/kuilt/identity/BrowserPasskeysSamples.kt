package us.tractat.kuilt.identity

import kotlin.random.Random

/**
 * The cookbook's browser-passkey snippet, in public API only. Compiled with the wasmJs tests and not
 * run: it asks a person to touch a passkey, which `BrowserPasskeysTest` stands in for with a fake
 * authenticator and the virtual-authenticator run with a real one.
 */
internal suspend fun sampleProtectABoardWithAPasskey(personas: PersonaStore, secureRandom: Random): RetirementOutcome? {
    // The rpId is the board's own domain, kept for persona signing alone: never for ordinary logins.
    val rpId = "board.example"
    // Offer a passkey only where its signatures will count: not on an IP or localhost, and only from https://board.example.
    if (BrowserPasskeys.availability(rpId) != PasskeyAvailability.Available) return null

    // The mint makes the passkey (the browser asks the person), commits to it under its rpId, and
    // records the rpId and the credential id with the persona, so nothing is left to record by hand.
    val board = personas.mint(secureRandom, listOf(BrowserPasskeys.recoveryKeySource(rpId, userName = "Ada's board")))

    // Later, deleting the board: the passkey, rebuilt from the record, retires the persona.
    val passkey = BrowserPasskey(personas.recoveryMethods(board.id).filterIsInstance<RecordedRecovery.Passkey>().single())
    return personas.retireAsRecovery(board.id, by = passkey)
}
