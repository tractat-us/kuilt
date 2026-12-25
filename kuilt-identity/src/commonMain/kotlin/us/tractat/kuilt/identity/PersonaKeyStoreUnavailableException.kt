package us.tractat.kuilt.identity

/**
 * A [PersonaKeyStore] failed as a whole: it could not take a lock it needs, or could not reach or
 * list the place it keeps its keys. A disk remounted read-only, a lock file or key directory the
 * process may not open, an IndexedDB database that will not open or drops its connection, and an Android
 * Keystore that cannot use a key made a moment ago are four.
 *
 * It says nothing about any one key. No key was found damaged, none is known to be missing, and
 * nothing was erased or replaced. So [PersonaStore.open] throws it rather than open with personas
 * hidden, and an app must not count it as a hidden persona, nor mint a new persona because of it.
 * Try again later, or tell the person their storage cannot be used.
 *
 * It is deliberately **not** an [IllegalStateException], the type [PersonaKeyStore.personaKey] throws
 * for one record it cannot use. A `catch` that hides one persona for that type must not take this
 * one in, and a subtype would be taken in silently.
 *
 * The [cause] is the platform's own exception where there is one, such as a file store's
 * `IOException`. Where the platform answers with a code or a text (an `errno`, an `OSStatus`, a DOM
 * error), the message carries it. It never carries key material.
 *
 * Public to construct, so that a [PersonaKeyStore] written outside kuilt can throw it too.
 */
public class PersonaKeyStoreUnavailableException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
