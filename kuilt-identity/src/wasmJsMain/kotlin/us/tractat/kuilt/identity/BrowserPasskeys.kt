@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.js.JsAny
import kotlin.random.Random

/**
 * Passkeys in the browser as a persona's recovery method: "protect this board with Touch ID or a
 * passkey" (spec Decided 31).
 *
 * Ask [availability] first, and offer a passkey only when it answers [PasskeyAvailability.Available].
 * Then pass [recoveryKeySource] to [PersonaStore.mint]: the persona commits to the passkey under its
 * rpId, and the store records the rpId and the credential id with the persona. To sign later, a
 * recovered device or a retirement ([PersonaStore.retireAsRecovery]) builds a [BrowserPasskey] from
 * that record.
 *
 * **The rpId must be dedicated to persona signing and never used for ordinary logins.** A login and a
 * statement signature are the same touch over a challenge the page chooses, so a relying party that
 * also does logins could set a login's challenge to the hash of a statement it wrote and collect a
 * signature on it. No verifier can tell the two apart; only keeping the rpId for persona signing does.
 *
 * Only ES256 passkeys are made, with no extensions asked for, and every signature counts only from
 * the origin `https://<rpId>` ([WebAuthnSignature]).
 */
public object BrowserPasskeys {
    /**
     * Whether this page can hold a passkey under [rpId] whose statements count: an IP address,
     * `localhost`, an insecure page, a browser without WebAuthn, or a page whose origin is not exactly
     * `https://<rpId>` each answer why not.
     */
    public fun availability(rpId: String): PasskeyAvailability = availabilityIn(NavigatorWebAuthn, rpId)

    /**
     * Makes a new ES256 passkey under [rpId] for [userName], the name the browser shows when it
     * offers the passkey, through `navigator.credentials.create`. The browser asks the person.
     *
     * [rpId] must be dedicated to persona signing; see the object's KDoc.
     *
     * @throws IllegalStateException when [availability] is not [PasskeyAvailability.Available], when
     *   the browser refuses (the person cancelled, say: the DOM error's name is in the message), or
     *   when the passkey it made is not ES256 on P-256.
     */
    public suspend fun create(rpId: String, userName: String): BrowserPasskey =
        createIn(NavigatorWebAuthn, rpId, userName, CryptographyRandom.Default)

    /**
     * A recovery source that makes one passkey under [rpId] for [userName] ([create]) the first time
     * a mint asks, and gives the same one to every ask after. A mint keeps the passkey before its key
     * signs and its retry asks no source, so this matters only when that first write fails: a retry
     * passed this same source commits the same passkey, while a new source, or this one after a page
     * reload, makes another and leaves the first committed to nothing. [rpId] must be dedicated to
     * persona signing; see the object's KDoc.
     */
    public fun recoveryKeySource(rpId: String, userName: String): RecoveryKeySource = OncePasskeySource { create(rpId, userName) }
}

/**
 * A passkey in this browser that signs persona statements: its WebAuthn [credentialId], its [key] and
 * the [rpId] it is bound to. Each [sign] asks the browser, which asks the person, through
 * `navigator.credentials.get` with the unpadded base64url of the layout's hash as the challenge, and
 * returns a [SignatureKind.WebAuthn] signature.
 *
 * It signs persona statements and nothing else: a layout whose tag is not `kuilt/persona` or
 * `kuilt/persona-…` is refused before the browser is asked.
 */
public class BrowserPasskey internal constructor(
    credentialId: ByteArray,
    override val key: DidKey,
    /** The relying party id the passkey is bound to. */
    public val rpId: String,
    private val client: WebAuthnClient,
) : StatementSigner {
    private val credential: ByteArray = credentialId.copyOf()

    /**
     * The passkey a store recorded ([PersonaStore.recoveryMethods]), to sign with again.
     *
     * @throws IllegalArgumentException when [recorded] has no credential id, which the browser needs
     *   to be asked for this passkey.
     */
    public constructor(recorded: RecordedRecovery.Passkey) : this(
        requireNotNull(recorded.credentialId) { "a passkey recorded without its credential id cannot be asked for" },
        recorded.method,
        recorded.rpId,
        NavigatorWebAuthn,
    )

    /** A copy of the passkey's WebAuthn credential id. */
    public val credentialId: ByteArray get() = credential.copyOf()

    /** This passkey as a recovery method, for [PersonaStore.recordRecovery]. */
    public val recorded: RecordedRecovery.Passkey get() = RecordedRecovery.Passkey(key, rpId, credential)

    /**
     * Asks the browser for the passkey's signature on [layout], and returns it only when it counts.
     *
     * A signature counts only from the page `https://<rpId>` ([WebAuthnSignature]), and a browser
     * signs from a subdomain or another origin under the same rpId all the same. So this page's
     * [availability][BrowserPasskeys.availability] is checked before the person is asked, and the
     * assertion that comes back is checked under [key] before it is returned: a signature the
     * persona's rules would drop is never handed to a writer, which would report it written.
     *
     * @throws IllegalArgumentException when [layout] is not a persona statement's layout.
     * @throws IllegalStateException when this page is not [PasskeyAvailability.Available] under
     *   [rpId] (the browser is not asked), when the browser refuses (the person cancelling included),
     *   or when the assertion it returns does not verify as [key]'s under [rpId].
     */
    @IdentityInternalApi
    override suspend fun sign(layout: ByteArray): StatementSignature {
        val tag = Layout.tagOrNull(layout)
        require(tag != null && isPersonaTag(tag)) { "a passkey signs only kuilt/persona layouts, not tag $tag" }
        val availability = availabilityIn(client, rpId)
        check(availability == PasskeyAvailability.Available) {
            "kuilt-identity: a passkey's signature under \"$rpId\" would not count from this page: $availability"
        }
        val hash = StatementHash.of(layout)
        val assertion = client.get(rpId, credential, hash.bytesUnsafe())
        val webAuthn = WebAuthnSignature(rpId, assertion.authenticatorData, assertion.clientDataJson, assertion.signature)
        check(webAuthn.verify(key, hash, KeyScheme.P256)) {
            "kuilt-identity: the browser's assertion by ${key.value} under \"$rpId\" does not verify, so it would not count " +
                "(its origin, rpId hash, user presence or signature is wrong): ${assertion.clientDataJson.decodeToString()}"
        }
        return webAuthn.toStatementSignature(key)
    }

    override fun toString(): String = "BrowserPasskey(${key.value}, \"$rpId\")"
}

/** [BrowserPasskeys.availability] over [client]: the rpId's own refusal first, then the page's. */
internal fun availabilityIn(client: WebAuthnClient, rpId: String): PasskeyAvailability = passkeyRpIdRefusal(rpId) ?: client.pageAvailability(rpId)

/** [BrowserPasskeys.create] over [client], drawing the user handle and the challenge from [random]. */
internal suspend fun createIn(client: WebAuthnClient, rpId: String, userName: String, random: Random): BrowserPasskey {
    val availability = availabilityIn(client, rpId)
    check(availability == PasskeyAvailability.Available) { "kuilt-identity: no passkey can sign persona statements under \"$rpId\" here: $availability" }
    val created = client.create(rpId, userName, random.nextBytes(USER_HANDLE_SIZE), random.nextBytes(CHALLENGE_SIZE))
    val attested = checkNotNull(attestedCredentialOrNull(created.authenticatorData, rpId)) {
        "kuilt-identity: the browser made a passkey under \"$rpId\" that is not an ES256 key on P-256, or its data is malformed"
    }
    check(attested.credentialId.contentEquals(created.rawId)) { "kuilt-identity: the browser's credential id is not the one its authenticator data attests" }
    return BrowserPasskey(attested.credentialId, attested.key, rpId, client)
}

private const val USER_HANDLE_SIZE = 16
private const val CHALLENGE_SIZE = 32

/** Makes its passkey once, on the first ask, and gives that one to every ask after. */
internal class OncePasskeySource(private val make: suspend () -> BrowserPasskey) : RecoveryKeySource {
    private val lock = Mutex()
    private var made: BrowserPasskey? = null

    override suspend fun methodFor(salt: ByteArray): RecordedRecovery = lock.withLock { (made ?: make().also { made = it }).recorded }
}

/** What the browser's WebAuthn does for [BrowserPasskeys]: the seam a test replaces. */
internal interface WebAuthnClient {
    /** Whether this page can make passkeys whose statements count under [rpId], the rpId's own refusals aside. */
    fun pageAvailability(rpId: String): PasskeyAvailability

    /** A new ES256 passkey: `navigator.credentials.create`. */
    suspend fun create(rpId: String, userName: String, userHandle: ByteArray, challenge: ByteArray): Creation

    /** An assertion over [challenge] by the passkey [credentialId]: `navigator.credentials.get`. */
    suspend fun get(rpId: String, credentialId: ByteArray, challenge: ByteArray): Assertion

    class Creation(val rawId: ByteArray, val authenticatorData: ByteArray)

    class Assertion(val authenticatorData: ByteArray, val clientDataJson: ByteArray, val signature: ByteArray)
}

/** The page's own `navigator.credentials`. */
internal object NavigatorWebAuthn : WebAuthnClient {
    override fun pageAvailability(rpId: String): PasskeyAvailability = when (val origin = webAuthnPageOrigin()) {
        INSECURE -> PasskeyAvailability.InsecureContext
        UNSUPPORTED -> PasskeyAvailability.Unsupported
        WebAuthnSignature.origin(rpId) -> PasskeyAvailability.Available
        else -> PasskeyAvailability.PageOriginIsNotTheRpId(origin)
    }

    override suspend fun create(rpId: String, userName: String, userHandle: ByteArray, challenge: ByteArray): WebAuthnClient.Creation {
        val made = webAuthnCall("creating a passkey") { signal, onSuccess, onError ->
            webAuthnCreate(rpId, userName, userHandle.toUint8Array(), challenge.toUint8Array(), signal, onSuccess, onError)
        }
        return WebAuthnClient.Creation(jsField(made, "rawId").toByteArray(), jsField(made, "authenticatorData").toByteArray())
    }

    override suspend fun get(rpId: String, credentialId: ByteArray, challenge: ByteArray): WebAuthnClient.Assertion {
        val got = webAuthnCall("asking a passkey to sign") { signal, onSuccess, onError ->
            webAuthnGet(rpId, credentialId.toUint8Array(), challenge.toUint8Array(), signal, onSuccess, onError)
        }
        return WebAuthnClient.Assertion(
            jsField(got, "authenticatorData").toByteArray(),
            jsField(got, "clientDataJSON").toByteArray(),
            jsField(got, "signature").toByteArray(),
        )
    }

    private const val INSECURE = "insecure"
    private const val UNSUPPORTED = "unsupported"
}

/**
 * Runs a WebAuthn bridge and awaits its callback. A failure throws [IllegalStateException] carrying
 * the DOM error's name and message: `NotAllowedError` when the person cancels or the prompt times out.
 *
 * The bridge is handed an `AbortSignal`, and a caller cancelled while it waits aborts it, so the
 * browser takes its prompt down rather than leave the person a dialog nobody is waiting on.
 */
private suspend fun webAuthnCall(
    doing: String,
    start: (signal: JsAny, onSuccess: (JsAny) -> Unit, onError: (String) -> Unit) -> Unit,
): JsAny {
    val controller = newAbortController()
    val result = CompletableDeferred<JsAny>()
    start(abortSignalOf(controller), { result.complete(it) }, { result.completeExceptionally(IllegalStateException("kuilt-identity: WebAuthn failed $doing ($it)")) })
    var settled = false
    try {
        return result.await().also { settled = true }
    } finally {
        // Aborting a call that already failed does nothing, so only a success skips it.
        if (!settled) abortController(controller)
    }
}

@JsFun("() => new AbortController()")
private external fun newAbortController(): JsAny

@JsFun("(c) => c.signal")
private external fun abortSignalOf(controller: JsAny): JsAny

@JsFun("(c) => { try { c.abort(); } catch (e) {} }")
private external fun abortController(controller: JsAny)

// ── Bridges ───────────────────────────────────────────────────────────────────
//
// As in WebCryptoDeviceKeyStore: every call that can throw synchronously hands its error to
// `onError`, since a JS throw crossing the bridge would arrive as a JsException (#3143). No extension
// is asked for, the payment extension included (Iain's ruling on #3958).

/** `"insecure"`, `"unsupported"`, or the page's origin, which never spells either. */
@JsFun(
    """
    () => {
        if (!globalThis.isSecureContext) return 'insecure';
        if (typeof PublicKeyCredential === 'undefined' || !globalThis.navigator || !navigator.credentials) return 'unsupported';
        return globalThis.location.origin;
    }
    """,
)
private external fun webAuthnPageOrigin(): String

@JsFun(
    """
    (rpId, userName, userHandle, challenge, signal, onSuccess, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            navigator.credentials.create({ signal: signal, publicKey: {
                rp: { id: rpId, name: rpId },
                user: { id: userHandle, name: userName, displayName: userName },
                challenge: challenge,
                pubKeyCredParams: [{ type: 'public-key', alg: -7 }],
                authenticatorSelection: { residentKey: 'preferred', userVerification: 'preferred' },
                attestation: 'none',
            } }).then((credential) => {
                if (!credential || typeof credential.response.getAuthenticatorData !== 'function') {
                    onError('NotSupportedError: the browser reports no authenticator data');
                    return;
                }
                onSuccess({
                    rawId: new Uint8Array(credential.rawId),
                    authenticatorData: new Uint8Array(credential.response.getAuthenticatorData()),
                });
            }, (e) => onError(describe(e)));
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun webAuthnCreate(
    rpId: String,
    userName: String,
    userHandle: JsAny,
    challenge: JsAny,
    signal: JsAny,
    onSuccess: (JsAny) -> Unit,
    onError: (String) -> Unit,
)

@JsFun(
    """
    (rpId, credentialId, challenge, signal, onSuccess, onError) => {
        const describe = (e) => (e && e.name ? e.name + ': ' + e.message : String(e));
        try {
            navigator.credentials.get({ signal: signal, publicKey: {
                rpId: rpId,
                challenge: challenge,
                allowCredentials: [{ type: 'public-key', id: credentialId }],
                userVerification: 'preferred',
            } }).then((credential) => {
                if (!credential) { onError('NotAllowedError: no credential'); return; }
                onSuccess({
                    authenticatorData: new Uint8Array(credential.response.authenticatorData),
                    clientDataJSON: new Uint8Array(credential.response.clientDataJSON),
                    signature: new Uint8Array(credential.response.signature),
                });
            }, (e) => onError(describe(e)));
        } catch (e) { onError(describe(e)); }
    }
    """,
)
private external fun webAuthnGet(
    rpId: String,
    credentialId: JsAny,
    challenge: JsAny,
    signal: JsAny,
    onSuccess: (JsAny) -> Unit,
    onError: (String) -> Unit,
)

@JsFun("(o, name) => o[name]")
private external fun jsField(o: JsAny, name: String): JsAny
