package us.tractat.kuilt.identity

import kotlin.concurrent.Volatile

/**
 * One [PersonaStore.open]'s reads of its keys, so a key store can ask a question whose answer holds for
 * all of them once. It lasts as long as the open does: the next one asks again.
 */
internal class ReadPass {
    /** Set once the platform's key store has been seen to work, so a key it refused is itself at fault. */
    @Volatile
    var keyStoreWorks: Boolean = false
}

/** A key store that makes use of a [ReadPass]. */
internal interface ReadsInAPass {
    /** [PersonaKeyStore.personaKey], as part of [pass]. */
    suspend fun personaKey(handle: PersonaKeyHandle, pass: ReadPass?): PersonaDeviceKey?
}

/**
 * The key under [handle], as part of [pass] on a store that takes one. On any other store, one an app
 * wrapped in its own included, it is a plain [PersonaKeyStore.personaKey]: the same answer, each key on
 * its own.
 */
internal suspend fun PersonaKeyStore.readIn(pass: ReadPass?, handle: PersonaKeyHandle): PersonaDeviceKey? =
    if (this is ReadsInAPass) personaKey(handle, pass) else personaKey(handle)
