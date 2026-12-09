package us.tractat.kuilt.identity

/** How a [StatementSignature] was made, which says how to check it. */
public enum class SignatureKind {
    /** ECDSA on P-256 over SHA-256 of the layout, as 64 raw `r ‖ s` bytes. */
    P256,

    /**
     * A WebAuthn assertion whose challenge is the layout's hash: a passkey's signature over
     * `authenticatorData ‖ SHA-256(clientDataJSON)`, with the relying party it was made for. The
     * value is a [WebAuthnSignature]'s encoding, and its KDoc says what makes one good.
     */
    WebAuthn,
}

/**
 * One signature on a persona statement: who signed ([signer]), how ([kind]), and the bytes.
 *
 * A statement lists these after its layout, proposer first. A [SignatureKind.P256] value is exactly
 * 64 bytes; a [SignatureKind.WebAuthn] one is a [WebAuthnSignature]'s encoding, at most
 * [Layout.MAX_FIELD_SIZE] bytes. Two signatures are equal when all three parts are.
 */
public class StatementSignature(
    /** The key that signed. */
    public val signer: DidKey,
    /** How it signed. */
    public val kind: SignatureKind,
    value: ByteArray,
) {
    private val bytes: ByteArray = value.copyOf()

    /**
     * The value, read once, here: what [verifiesOver] checks and [committedKey] names. A signature
     * whose value does not read as its kind is never built, so neither has a case for one.
     */
    internal val parsed: ParsedSignature = when (kind) {
        SignatureKind.P256 -> {
            require(bytes.size == Layout.SIGNATURE_SIZE) { "a P-256 signature is ${Layout.SIGNATURE_SIZE} bytes, not ${bytes.size}" }
            ParsedSignature.RawP256(bytes)
        }
        SignatureKind.WebAuthn -> {
            Layout.requireFieldSize(bytes.size) { "a WebAuthn signature" }
            ParsedSignature.Assertion(
                requireNotNull(WebAuthnSignature.decodeOrNull(bytes)) {
                    "a WebAuthn signature's value is a WebAuthnSignature's encoding: four u16-framed parts, an rpId first"
                },
            )
        }
    }

    /** A copy of the signature's bytes. */
    public val value: ByteArray get() = bytes.copyOf()

    /** The bytes themselves, for this module's encoders and verifiers, which never write to them. */
    internal fun valueUnsafe(): ByteArray = bytes

    /**
     * The key this signature's signer is, as a persona commits to it: for a WebAuthn signature, with
     * the rpId it carries. Says nothing about whether the signature is good; [verifiedCommittedKeys]
     * keeps only those that are.
     */
    internal fun committedKey(): CommittedKey = when (val value = parsed) {
        is ParsedSignature.RawP256 -> CommittedKey(signer, kind, rpId = "")
        is ParsedSignature.Assertion -> CommittedKey(signer, kind, value.webAuthn.rpId)
    }

    override fun equals(other: Any?): Boolean =
        other is StatementSignature && signer == other.signer && kind == other.kind && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = (signer.hashCode() * 31 + kind.hashCode()) * 31 + bytes.contentHashCode()

    override fun toString(): String = "StatementSignature(${signer.value}, $kind, ${bytes.toHexString()})"
}

/** A [StatementSignature]'s value as its kind reads it, one arm per [SignatureKind]. */
internal sealed interface ParsedSignature {
    /** 64 raw `r ‖ s` bytes, over the layout itself. */
    class RawP256(val rs: ByteArray) : ParsedSignature

    /** A passkey's assertion, over the layout's hash. */
    class Assertion(val webAuthn: WebAuthnSignature) : ParsedSignature
}

/**
 * A key that signs persona statements: a persona device key, or (later) a passkey kept as a
 * recovery method.
 *
 * Implementations must sign exactly the bytes they are given and return a [StatementSignature]
 * whose `signer` is [key].
 *
 * @sample us.tractat.kuilt.identity.sampleIncept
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
 * The proposer must also sign in the kind its layout fixes: a device-signed statement's dot (an
 * inception's first key included) is a device key's, so only a [SignatureKind.P256] entry by it
 * counts, as proposer or as anything else. Otherwise a device key's P-256 signature over some other
 * message could be passed off as a WebAuthn assertion by grinding an rpId whose hash matches that
 * message's opening bytes, and a statement's tag would separate it from other kuilt signatures only
 * by that work factor. A recovery-signed layout names its signer's key but not its kind, so either
 * kind may propose one.
 *
 * Empty when no signature by the proposer checks out: such a statement is evidence of nothing. A bad
 * co-signature is dropped on its own. A [SignatureKind.WebAuthn] signature is checked as
 * [WebAuthnSignature] says, against the rpId it carries; whether that signer and rpId are a key the
 * persona committed to is the persona's rules' question, which [verifiedCommittedKeys] serves.
 *
 * @throws IllegalStateException when [scheme] cannot run on this platform at all, which is not a
 *   verdict on any signature.
 */
@IdentityInternalApi
public suspend fun PersonaStatement.verifiedSigners(scheme: KeyScheme): Set<DidKey> =
    verifiedEntries(scheme).mapTo(linkedSetOf()) { it.signer }

/** [verifiedSigners] in [KeyScheme.P256], the scheme every real device uses. */
public suspend fun PersonaStatement.verifiedSigners(): Set<DidKey> = verifiedSigners(KeyScheme.P256)

/**
 * The keys this statement's good signatures were made by, as a persona commits to them: each
 * [StatementSignature.committedKey] of an entry that verified, by the rules of [verifiedSigners].
 * Empty exactly when [verifiedSigners] is.
 *
 * This, not [verifiedSigners], is what a persona's rules reveal a commitment from. A signer set drops
 * the kind and the rpId, so a reveal built from it would read them off any entry by a verified signer:
 * a copy listing the passkey's good assertion under one rpId beside an unverifiable entry naming the
 * committed rpId would then reveal the committed key on the strength of a signature that never
 * checked out. Each key here comes from an entry that did.
 *
 * @throws IllegalStateException as [verifiedSigners] does.
 */
@IdentityInternalApi
internal suspend fun PersonaStatement.verifiedCommittedKeys(scheme: KeyScheme): Set<CommittedKey> =
    verifiedEntries(scheme).mapTo(linkedSetOf()) { it.committedKey() }

/**
 * The listed entries that verify, the proposer's first: one per committed key, so a second entry for a
 * key already proven is not checked again, and none at all unless the proposer's does. An entry by the
 * proposer in a kind other than the one its layout fixes ([proposerKind]) is never checked.
 */
@IdentityInternalApi
private suspend fun PersonaStatement.verifiedEntries(scheme: KeyScheme): List<StatementSignature> {
    val proposer = proposer
    val fixedKind = proposerKind
    val layout = layout
    val hash = hash
    val eligible = signatures.filter { it.signer != proposer || fixedKind == null || it.kind == fixedKind }
    // The proposer first: without it nothing else is worth a verification.
    val proposed = eligible.firstOrNull { it.signer == proposer && it.verifiesOver(layout, hash, scheme) } ?: return emptyList()
    val verified = mutableListOf(proposed)
    val proven = mutableSetOf(proposed.committedKey())
    for (signature in eligible) {
        val key = signature.committedKey()
        if (key !in proven && signature.verifiesOver(layout, hash, scheme)) {
            verified += signature
            proven += key
        }
    }
    return verified
}

/**
 * The kind this statement's layout fixes for its proposer's signature, or `null` when it fixes none:
 * [SignatureKind.P256] for a device-signed statement, whose dot is a device key's, and `null` for a
 * recovery-signed one, whose signer may be a passkey or a P-256 recovery key.
 */
internal val PersonaStatement.proposerKind: SignatureKind?
    get() = when (this) {
        is PersonaScopedStatement -> when (causal) {
            is CausalFields.Device -> SignatureKind.P256
            is CausalFields.Recovery -> null
        }
    }

/**
 * Whether this entry is a good signature over [statement] in [scheme], as [verifiedSigners] judges one:
 * a P-256 value over the layout, a WebAuthn assertion over the layout's hash. Says nothing about
 * whether its signer is one the statement wants; a persona graph asks that of the proposer alone.
 *
 * @throws IllegalStateException as [verifiedSigners] does.
 */
@IdentityInternalApi
internal suspend fun StatementSignature.verifies(statement: PersonaStatement, scheme: KeyScheme): Boolean =
    verifiesOver(statement.layout, statement.hash, scheme)

@IdentityInternalApi
private suspend fun StatementSignature.verifiesOver(layout: ByteArray, hash: StatementHash, scheme: KeyScheme): Boolean =
    when (val value = parsed) {
        is ParsedSignature.RawP256 -> scheme.verify(signer, layout, value.rs)
        // A passkey signs the layout's hash as its challenge, never the layout itself; the scheme's
        // listed origins are the only ones beyond https://<rpId> that count.
        is ParsedSignature.Assertion -> value.webAuthn.verify(signer, hash, scheme, scheme.passkeyOrigins)
    }
