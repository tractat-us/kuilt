package us.tractat.kuilt.identity

/** How a [StatementSignature] was made, which says how to check it. */
public enum class SignatureKind {
    /** ECDSA on P-256 over SHA-256 of the layout, as 64 raw `r ‖ s` bytes. */
    P256,

    /**
     * A WebAuthn assertion whose challenge is the layout's hash: a passkey's signature over
     * `authenticatorData ‖ SHA-256(clientDataJSON)`. Not checked yet: [verifiedSigners] discards
     * one as it discards a bad signature.
     */
    WebAuthn,
}

/**
 * One signature on a persona statement: who signed ([signer]), how ([kind]), and the bytes.
 *
 * A statement lists these after its layout, proposer first. A [SignatureKind.P256] value is exactly
 * 64 bytes; a [SignatureKind.WebAuthn] one is at most [Layout.MAX_FIELD_SIZE] bytes. Two signatures
 * are equal when all three parts are.
 */
public class StatementSignature(
    /** The key that signed. */
    public val signer: DidKey,
    /** How it signed. */
    public val kind: SignatureKind,
    value: ByteArray,
) {
    private val bytes: ByteArray = value.copyOf()

    init {
        when (kind) {
            SignatureKind.P256 -> require(bytes.size == Layout.SIGNATURE_SIZE) {
                "a P-256 signature is ${Layout.SIGNATURE_SIZE} bytes, not ${bytes.size}"
            }
            SignatureKind.WebAuthn -> Layout.requireFieldSize(bytes.size) { "a WebAuthn signature" }
        }
    }

    /** A copy of the signature's bytes. */
    public val value: ByteArray get() = bytes.copyOf()

    /** The bytes themselves, for this module's encoders and verifiers, which never write to them. */
    internal fun valueUnsafe(): ByteArray = bytes

    override fun equals(other: Any?): Boolean =
        other is StatementSignature && signer == other.signer && kind == other.kind && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = (signer.hashCode() * 31 + kind.hashCode()) * 31 + bytes.contentHashCode()

    override fun toString(): String = "StatementSignature(${signer.value}, $kind, ${bytes.toHexString()})"
}

/**
 * A key that signs persona statements: a persona device key, or (later) a passkey kept as a
 * recovery method.
 *
 * Implementations must sign exactly the bytes they are given and return a [StatementSignature]
 * whose `signer` is [key].
 */
public interface StatementSigner {
    /** The key that signs. */
    public val key: DidKey

    /**
     * Signs [layout], a persona statement's layout.
     *
     * Behind [IdentityInternalApi] for the reason [DeviceKey.sign] is: this signs raw bytes, so an
     * app that signed whatever a peer handed it could be made to sign one of kuilt's statements.
     */
    @IdentityInternalApi
    public suspend fun sign(layout: ByteArray): StatementSignature
}

/**
 * This key as a [StatementSigner] of [SignatureKind.P256] signatures.
 *
 * It signs persona statements and nothing else: [StatementSigner.sign] refuses a layout whose tag is
 * not `kuilt/persona` or `kuilt/persona-…`, so it cannot be used to sign an admission proof, a
 * grant or any other kuilt statement with this key.
 */
public fun DeviceKey.asStatementSigner(): StatementSigner = DeviceKeyStatementSigner(this)

private class DeviceKeyStatementSigner(private val device: DeviceKey) : StatementSigner {
    override val key: DidKey get() = device.id

    /**
     * @throws IllegalArgumentException when [layout] is not a persona statement's layout.
     * @throws IllegalStateException when the key returns a signature that is not 64 bytes.
     */
    @IdentityInternalApi
    override suspend fun sign(layout: ByteArray): StatementSignature {
        val tag = Layout.tagOrNull(layout)
        require(tag != null && isPersonaTag(tag)) { "a persona statement signer signs only kuilt/persona layouts, not tag $tag" }
        val signature = device.sign(layout)
        check(signature.size == Layout.SIGNATURE_SIZE) {
            "kuilt-identity: a DeviceKey returned a ${signature.size}-byte signature; raw r‖s for P-256 is ${Layout.SIGNATURE_SIZE}"
        }
        return StatementSignature(device.id, SignatureKind.P256, signature)
    }

    override fun toString(): String = "StatementSigner(${device.id.value})"
}

/** Whether [tag] is a persona statement's: `kuilt/persona` itself, or `kuilt/persona-…`. */
internal fun isPersonaTag(tag: String): Boolean = tag == PERSONA_TAG || tag.startsWith("$PERSONA_TAG-")

internal const val PERSONA_TAG: String = "kuilt/persona"

/**
 * The signers whose signatures on this statement are good in [scheme]: the [proposer][PersonaStatement.proposer]
 * and every co-signer with a signature that checks out, each once.
 *
 * The proposer is judged by key, not by where its signature sits in the list: the statement stands
 * when **any** listed signature by the proposer checks out. The layout fixes the proposer (a
 * device-signed statement's dot, an inception's first key, a recovery-signed statement's named
 * signer), so a copy that lists a garbage
 * signature by the proposer beside, or instead of, a good one cannot drop a statement someone else
 * holds intact. Anyone can mint such a copy without a key, and it shares the good copy's hash.
 *
 * Empty when no signature by the proposer checks out: such a statement is evidence of nothing. A bad
 * co-signature is dropped on its own. A [SignatureKind.WebAuthn] signature counts as a bad one until
 * its verifier lands.
 *
 * @throws IllegalStateException when [scheme] cannot run on this platform at all, which is not a
 *   verdict on any signature.
 */
@IdentityInternalApi
public suspend fun PersonaStatement.verifiedSigners(scheme: KeyScheme): Set<DidKey> {
    val listed = signatures
    val proposer = proposer
    val layout = layout
    // The proposer first: without it nothing else is worth a verification.
    if (listed.none { it.signer == proposer && it.verifiesOver(layout, scheme) }) return emptySet()
    val verified = linkedSetOf(proposer)
    for (signature in listed) {
        if (signature.signer !in verified && signature.verifiesOver(layout, scheme)) verified += signature.signer
    }
    return verified
}

/** [verifiedSigners] in [KeyScheme.P256], the scheme every real device uses. */
public suspend fun PersonaStatement.verifiedSigners(): Set<DidKey> = verifiedSigners(KeyScheme.P256)

@IdentityInternalApi
private suspend fun StatementSignature.verifiesOver(layout: ByteArray, scheme: KeyScheme): Boolean = when (kind) {
    SignatureKind.P256 -> scheme.verify(signer, layout, valueUnsafe())
    SignatureKind.WebAuthn -> false
}
