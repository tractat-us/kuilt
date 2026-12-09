package us.tractat.kuilt.identity

/**
 * How one device makes keys, reads a key named from outside, and checks a signature. A room uses one
 * scheme for everything it signs and checks, and takes it from its [DeviceKeyStore.keyScheme].
 *
 * There is one scheme for real use, [P256]: ECDSA on P-256, through the platform's own provider. It
 * is what every [DeviceKeyStore] answers unless it says otherwise. Any other scheme is reachable only
 * through an opt-in: this type's own `@IdentityInternalApi`, which a store on an arbitrary scheme
 * needs (`InMemoryDeviceKeyStore(scheme)`, or an implementor overriding [DeviceKeyStore.keyScheme]),
 * or `:kuilt-identity-test`'s `@TestOnlyKeyScheme` for its fake. No default, no deserialisation path
 * and no [DidKey] ever selects one.
 *
 * **A scheme also says which passkey origins count** ([passkeyOrigins]), because every check that
 * reads a passkey's signature already takes the room's scheme and nothing else. An app lists its own
 * with [DeviceKeyStore.acceptingPasskeyOrigins], the one way to that list without an opt-in; the
 * scheme it answers is the store's own with the list beside it, so it signs and checks every
 * signature exactly as the store's did, and only a passkey's origin rule widens. Like the scheme, the
 * list belongs to the room: no frame, no stored statement and no [DidKey] carries one, and two schemes
 * are the same only when their lists are equal ([signsLike] compares the algorithm alone).
 *
 * **Why the seam exists.** On wasmJs every [P256] operation is a WebCrypto promise. A room test
 * running under `runTest` that waits on one stops being a virtual-time test, so the room and timer
 * tests in other kuilt modules check signatures with a synchronous fake scheme instead. That fake
 * lives in `:kuilt-identity-test`, behind its own tests-only opt-in, and never in this module.
 * Real P-256 stays covered here, by this module's own tests and its signature vectors.
 *
 * **The scheme belongs to the room, never to the key.** A [DidKey] carries no scheme: a key read off
 * the wire is checked under whatever scheme the reading room was built with. So a room on [P256]
 * checks every signature with ECDSA, whatever a peer sends, and a fake signature is just a wrong one.
 *
 * Every member may be called from many coroutines at once, on a multi-threaded dispatcher.
 */
@IdentityInternalApi
public interface KeyScheme {
    /**
     * A new key in this scheme, held in memory only.
     *
     * @throws IllegalStateException when this scheme cannot make a key on this platform.
     */
    public suspend fun generate(): DeviceKey

    /**
     * The key [value] names, as far as this scheme can check it from outside. [P256] is [DidKey.parse].
     *
     * A key inside a received frame does not come through here: it decodes with [DidKey]'s serializer,
     * which checks its syntax only, and [verify] does the rest.
     *
     * @throws IllegalArgumentException when [value] does not name a key this scheme accepts.
     */
    public suspend fun parse(value: String): DidKey

    /**
     * Whether [signature] is [key]'s signature over [message] in this scheme. Never throws on bad
     * input: a malformed key or signature is `false`.
     *
     * @throws IllegalStateException when this scheme cannot run on this platform at all, which is not
     *   a verdict on the signature.
     */
    public suspend fun verify(key: DidKey, message: ByteArray, signature: ByteArray): Boolean

    /**
     * The origins a passkey's assertion may name beyond `https://<rpId>` and still count, each compared
     * exactly ([PasskeyOrigin]). Empty unless the app listed some, which is the passkey's own origin
     * rule alone ([WebAuthnSignature]); a scheme lists some only through
     * [DeviceKeyStore.acceptingPasskeyOrigins], or an implementor overriding this.
     */
    public val passkeyOrigins: Set<PasskeyOrigin> get() = emptySet()

    public companion object {
        /**
         * ECDSA on P-256 over SHA-256, through the platform's own provider: [DeviceKey.generate],
         * [DidKey.parse] and [DidKey.verify], unchanged.
         */
        public val P256: KeyScheme = P256KeyScheme
    }
}

/** The real scheme: each member is the public operation it names, so the seam adds no behaviour. */
@IdentityInternalApi
private object P256KeyScheme : KeyScheme {
    override suspend fun generate(): DeviceKey = DeviceKey.generate()

    override suspend fun parse(value: String): DidKey = DidKey.parse(value)

    override suspend fun verify(key: DidKey, message: ByteArray, signature: ByteArray): Boolean = key.verify(message, signature)

    override fun toString(): String = "KeyScheme.P256"
}

/**
 * Whether this scheme and [other] sign and check with the same algorithm, whatever passkey origins
 * either lists: what a room asks of a key made elsewhere, such as an ephemeral persona's, which signs
 * no passkey assertion. Compared by class, with a list of origins looked through.
 */
@IdentityInternalApi
public fun KeyScheme.signsLike(other: KeyScheme): Boolean = unlisted::class == other.unlisted::class

/**
 * This scheme with exactly [origins] as its [KeyScheme.passkeyOrigins], whatever it listed before; this
 * scheme's own algorithm when [origins] is empty, so an empty list is the shipped scheme, unchanged.
 */
@IdentityInternalApi
internal fun KeyScheme.listing(origins: Set<PasskeyOrigin>): KeyScheme =
    if (origins.isEmpty()) unlisted else ListedOrigins(unlisted, origins.toSet())

/** The scheme this one signs and checks with, with no passkey origins listed. */
@IdentityInternalApi
private val KeyScheme.unlisted: KeyScheme get() = (this as? ListedOrigins)?.base ?: this

/**
 * [base] with [passkeyOrigins] listed: every operation is [base]'s, so the list widens a passkey's
 * origin rule and nothing else. Equal to another with the same [base] and the same list.
 */
@IdentityInternalApi
private class ListedOrigins(val base: KeyScheme, override val passkeyOrigins: Set<PasskeyOrigin>) : KeyScheme {
    override suspend fun generate(): DeviceKey = base.generate()

    override suspend fun parse(value: String): DidKey = base.parse(value)

    override suspend fun verify(key: DidKey, message: ByteArray, signature: ByteArray): Boolean = base.verify(key, message, signature)

    override fun equals(other: Any?): Boolean = other is ListedOrigins && base == other.base && passkeyOrigins == other.passkeyOrigins

    override fun hashCode(): Int = base.hashCode() * 31 + passkeyOrigins.hashCode()

    override fun toString(): String = "$base accepting passkey origins ${passkeyOrigins.sortedBy { it.value }}"
}
