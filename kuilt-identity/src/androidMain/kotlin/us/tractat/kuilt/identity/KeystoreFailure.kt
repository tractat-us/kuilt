package us.tractat.kuilt.identity

import android.annotation.SuppressLint
import android.security.KeyStoreException
import android.security.keystore.BackendBusyException
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import java.security.UnrecoverableKeyException
import kotlin.time.Duration.Companion.hours

/**
 * Something that stopped the store reading its key: an exception from loading or signing, or a
 * certificate that did not come back for a key that did.
 */
internal sealed interface KeystoreFailure {
    /** What the warning says it was, in words that carry no key material. */
    val description: String

    /** The throwable behind it, if there was one: the warning logs it, Keystore code and all. */
    val cause: Throwable?

    /** The Keystore threw [error] while the store [doing] — "loading the key", "signing its self-test". */
    class Thrown(val doing: String, val error: Throwable) : KeystoreFailure {
        override val description: String get() = "${error::class.simpleName} while $doing"
        override val cause: Throwable get() = error
    }

    /**
     * The key came back and its certificate did not. `getCertificate` returns `null` on a Keystore
     * failure as well as on a missing certificate, so this is never proof the certificate is gone.
     */
    object NoCertificate : KeystoreFailure {
        override val description: String = "the key came back and its certificate did not"
        override val cause: Throwable? = null
    }
}

/** What the store does about a [KeystoreFailure]. */
internal sealed interface FailureVerdict {
    /** The key is damaged for good: delete it and make a new one. */
    class Replace(val why: String) : FailureVerdict

    /**
     * The Keystore says the failure is its own and will pass — transient, or waiting for the user: throw
     * and keep the key, however long it lasts.
     */
    object Keep : FailureVerdict

    /**
     * Nothing says the failure will pass, or whose it is — a system error included, since corrupt blob
     * metadata answers one too: throw and keep the key, unless the Keystore has been failing for
     * [UNKNOWN_CAUSE_PATIENCE] with no successful read in between — then replace it if a throwaway key works
     * and the key then fails again, and keep it otherwise (Decided 29, amended by #4478).
     */
    object Unknown : FailureVerdict
}

/** How long a run of failures of unknown cause lasts before the key may be replaced (Decided 29, amended by #4478). */
internal val UNKNOWN_CAUSE_PATIENCE = 1.hours

/** The first Android version whose `android.security.KeyStoreException` says what kind of failure it was. */
internal const val KEYSTORE_EXCEPTION_API: Int = 33

/**
 * The public `KeyStoreException` codes that blame the key: `ERROR_KEY_DOES_NOT_EXIST` (6, from
 * `KEY_NOT_FOUND` and `KEY_PERMANENTLY_INVALIDATED`) and `ERROR_KEY_CORRUPTED` (7, from `VALUE_CORRUPTED`).
 * Not `ERROR_KEYMINT_FAILURE` (10): AOSP puts `INVALID_KEY_BLOB` there beside passing TEE faults
 * (`MEMORY_ALLOCATION_FAILED`, `TOO_MANY_OPERATIONS`, `HARDWARE_NOT_YET_AVAILABLE`, vendor codes), so
 * it says nothing about whose failure it was.
 */
private val KEY_SPECIFIC_CODES = setOf(6, 7)

/**
 * Decided 29, as AOSP's Keystore reports failures: read from source, then measured on software-backed
 * emulators (#3226). A key blob of random bytes signs into code 10, `INVALID_KEY_BLOB`, so it waits out
 * the hour; deleting a key's metadata rows answers code 7; a stopped keystore2 throws a bare
 * `NullPointerException`, of unknown cause. A corrupted blob-metadata row answers `SYSTEM_ERROR`
 * ("Failed to load key blob"), the same code a Keystore that is merely failing right now answers. So
 * a system error is of unknown cause: the key is kept for the hour, then replaced, since damaged
 * metadata should be replaced rather than kept (#3761).
 *
 * **Amended (#4478): the hour alone does not replace a key.** Time says a failure lasts, not whose it is. So
 * once the hour is up the store tries a throwaway key. A Keystore that makes, uses and deletes one works, so
 * the key is read once more: if that fails too, and not in a way [blame] calls the Keystore's own, the key is
 * damaged and is replaced. A Keystore that does not is itself unwell: the key is kept for as long as that
 * lasts. Decided 29 is the identity design's; the personas design has another of that number.
 *
 * - **`KeyPermanentlyInvalidatedException`, on any version:** the Keystore's verdict that the key will
 *   never sign again. [FailureVerdict.Replace].
 * - **Android 13 and later ([sdkInt] ≥ 33):** the `android.security.KeyStoreException` in the cause chain
 *   decides. Transient, or a wait for the user, is the Keystore's own trouble: [FailureVerdict.Keep].
 *   A code that blames the key ([KEY_SPECIFIC_CODES]) replaces. With no such cause, an
 *   `UnrecoverableKeyException` is a verdict on the stored key (a permanently invalidated key at load, an
 *   EC key with no certificate) and replaces. Everything else is [FailureVerdict.Unknown], a system
 *   error included.
 * - **Below 33:** no public API says whose failure it is, so everything else is [FailureVerdict.Unknown].
 *
 * The keep test reads `isTransientFailure()` and `requiresUserAuthentication()`, never `isSystemError()`
 * alone. AOSP flags every transient code a system error too (`SECURE_HW_BUSY`,
 * `SECURE_HW_COMMUNICATION_FAILED`, `KEY_RATE_LIMIT_EXCEEDED`, `ATTESTATION_APPLICATION_ID_MISSING`,
 * `INVALID_OPERATION_HANDLE` and four attestation codes), and `KM_ERROR_DEVICE_LOCKED` is a system
 * error that waits for the user; each of those still keeps.
 *
 * The bound this leaves: [FailureVerdict.Keep] never replaces, so a key that fails forever with a
 * transient code, or waits forever for a user, throws on every launch until the app's data is cleared.
 * An outage over an hour long that answers a system error or a code with no flag (`SYSTEM_ERROR`,
 * `BACKEND_BUSY`, a dead keystore2 binder) keeps the key too. An outage that ends just after the failed read
 * costs nothing, because the second read then succeeds. What is left is a Keystore that fails the key, works
 * for the throwaway key, and fails the key again, twice without saying it will pass: that is taken for damage.
 */
@SuppressLint("NewApi") // Every KeyStoreException call is behind sdkInt >= KEYSTORE_EXCEPTION_API, which lint cannot see.
internal fun judge(failure: KeystoreFailure, sdkInt: Int): FailureVerdict {
    if (failure is KeystoreFailure.Thrown && failure.error is KeyPermanentlyInvalidatedException) {
        return FailureVerdict.Replace("the Keystore reports it permanently invalidated")
    }
    if (sdkInt < KEYSTORE_EXCEPTION_API) return FailureVerdict.Unknown
    val error = (failure as? KeystoreFailure.Thrown)?.error ?: return FailureVerdict.Unknown
    val keystore = error.causes().filterIsInstance<KeyStoreException>().firstOrNull()
    return when {
        keystore == null && error is UnrecoverableKeyException ->
            FailureVerdict.Replace("the Keystore cannot recover it (UnrecoverableKeyException)")
        keystore == null -> FailureVerdict.Unknown
        keystore.isTransientFailure || keystore.requiresUserAuthentication() -> FailureVerdict.Keep
        keystore.numericErrorCode in KEY_SPECIFIC_CODES ->
            FailureVerdict.Replace("the Keystore reports it damaged (KeyStoreException code ${keystore.numericErrorCode})")
        else -> FailureVerdict.Unknown
    }
}

/** Whose fault a persona key's failed read is, as far as the Keystore says. */
internal enum class Blame {
    /** The key's: its persona is hidden and the others open. */
    KEY,

    /** The Keystore's own, and it says it will pass: nothing is known of any key. */
    KEYSTORE,

    /** It does not say. A throwaway key answers instead. */
    UNSAID,
}

/**
 * Whose fault [failure] is for a persona key, which is never replaced (#4462). It is [judge]'s reading of
 * the same evidence, and two exceptions more, whose documentation calls them temporary on every version:
 *
 * - **[Blame.KEY]**, where [judge] would replace a device key: `KeyPermanentlyInvalidatedException` (API
 *   23); and from API 33, `android.security.KeyStoreException` with `ERROR_KEY_DOES_NOT_EXIST` (6) or
 *   `ERROR_KEY_CORRUPTED` (7), or an `UnrecoverableKeyException` (API 1) with no such cause.
 * - **[Blame.KEYSTORE]**: from API 33, a `KeyStoreException` whose `isTransientFailure()` or
 *   `requiresUserAuthentication()` is true, whatever its code; and on every version
 *   `BackendBusyException` (API 31) and `UserNotAuthenticatedException` (API 23).
 * - **[Blame.UNSAID]**: everything else. From API 33 that is every other code, a system error with no
 *   transient flag (`ERROR_INTERNAL_SYSTEM_ERROR`, 4) and `ERROR_KEYMINT_FAILURE` (10) included. Below it,
 *   where `KeyStoreException` is not public, it is every other exception. On every version it is a bare
 *   `NullPointerException`, which a stopped keystore2 throws, and a certificate that did not come back.
 */
internal fun blame(failure: KeystoreFailure, sdkInt: Int): Blame = when (judge(failure, sdkInt)) {
    is FailureVerdict.Replace -> Blame.KEY
    FailureVerdict.Keep -> Blame.KEYSTORE
    FailureVerdict.Unknown ->
        if (failure.cause?.causes().orEmpty().any { it is BackendBusyException || it is UserNotAuthenticatedException }) Blame.KEYSTORE else Blame.UNSAID
}

private fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH)

/** How far down a cause chain [judge] looks; a chain is two or three links in practice. */
private const val MAX_CAUSE_DEPTH = 8
