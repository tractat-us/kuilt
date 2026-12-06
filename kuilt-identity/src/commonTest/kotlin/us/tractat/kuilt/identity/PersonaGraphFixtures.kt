@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import kotlin.random.Random

/**
 * Builders for persona graph tests, on the fake key scheme so every target stays on virtual time.
 * A fake signature is recomputable by anyone, but the scheme still refuses one under another key or
 * over other bytes, which is all a graph test asks of it.
 */
internal object Graphs {
    val scheme: FakeKeyScheme = FakeKeyScheme(Random(3925))

    fun key(index: Int): DeviceKey = fakeDeviceKey(index)

    fun sealing(index: Int): PersonaSealingKey = PersonaSealingKey(fakeDidKey(100_000 + index).compressedPoint())

    /** An inception by key [first], committing [recovery], under a salt fixed by [first]. */
    suspend fun incept(first: Int, recovery: List<CommittedKey> = emptyList(), saltSeed: Int = first): Inception {
        val salt = countingBytes(saltSeed, Inception.SALT_SIZE)
        return Inception.incept(key(first).asStatementSigner(), sealing(first), recovery.map { Commitment.of(it, salt) }, salt)
    }

    /** The context entry naming [s]: its dot, or its recovery signer with seq 0. */
    fun entryOf(s: PersonaScopedStatement): ContextEntry = when (val causal = s.causal) {
        is CausalFields.Device -> ContextEntry(causal.dot.replica, causal.dot.seq, s.hash)
        is CausalFields.Recovery -> ContextEntry(causal.signer.replica, 0, s.hash)
    }

    /**
     * A device statement's causal fields for [by] after [previous], its own last statement (or none
     * at seq 1), having seen [seen]: one entry per statement named, the previous one included.
     */
    fun device(by: DeviceKey, previous: PersonaScopedStatement?, seen: List<PersonaScopedStatement> = emptyList()): CausalFields.Device {
        val prevSeq = (previous?.causal as? CausalFields.Device)?.dot?.seq ?: 0L
        val others = seen.filter { it.hash != previous?.hash }.map(::entryOf).filter { it.replica != by.id.replica }
        val own = listOfNotNull(previous?.let(::entryOf))
        return CausalFields.Device(Dot(by.id.replica, prevSeq + 1), previous?.hash, (others + own).distinct())
    }

    suspend fun endorse(persona: PersonaId, by: DeviceKey, causal: CausalFields, key: DidKey, rank: DeviceRank = DeviceRank.Trusted, signers: List<StatementSigner> = listOf(by.asStatementSigner())): Endorsement =
        Endorsement.signed(persona, causal, key, sealing(key.hashCode()), rank, signers)

    suspend fun revoke(persona: PersonaId, by: DeviceKey, causal: CausalFields, key: DidKey, keep: List<DidKey> = emptyList()): Revocation =
        Revocation.signed(persona, causal, key, keep, listOf(by.asStatementSigner()))

    suspend fun retire(persona: PersonaId, by: DeviceKey, causal: CausalFields): Retirement =
        Retirement.signed(persona, causal, listOf(by.asStatementSigner()))

    /** [statement]'s wire with [signatures] as its list instead, read back. */
    fun relisted(statement: PersonaStatement, signatures: List<StatementSignature>): PersonaStatement =
        requireNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(statement.layout, signatures))) { "relisted copy does not decode" }

    suspend fun graphOf(inception: Inception): PersonaGraph = requireNotNull(PersonaGraph.of(inception, scheme))

    suspend fun PersonaGraph.with(vararg statements: PersonaStatement): PersonaGraph = merge(statements.toList(), scheme).graph

    /** Each stored statement's wire, in hash order: what two replicas compare to say they hold the same bytes. */
    fun PersonaGraph.storedWires(): List<String> = statements.map { it.wire.toHexString() }
}

/**
 * A fake passkey: its "authenticator" signs `authenticatorData ‖ SHA-256(clientDataJSON)` with the
 * fake scheme, DER-encoded, so a WebAuthn entry verifies on the fake scheme exactly as a real one does
 * on P-256: the rpId hash, user presence, the type, the challenge and the origin all checked. The
 * origin is written out here as `https://` and the rpId, the one a browser on the passkey's own site
 * reports, rather than read from the verifier, so a change to the verifier's origin rule reds these
 * tests instead of moving the fixture with it.
 *
 * Built over [device], it is that device key's own secret: a passkey whose key a persona may also
 * hold as a device, which #4066's rules keep apart. [origin] is that site's unless a test says
 * otherwise: from `https://www.<rpId>` a browser signs all the same, and the signature never counts.
 */
internal class FakePasskey(
    private val device: DeviceKey,
    private val rpId: String,
    private val origin: String = "https://$rpId",
) : StatementSigner {
    constructor(index: Int, rpId: String, origin: String = "https://$rpId") : this(fakeDeviceKey(index), rpId, origin)

    override val key: DidKey get() = device.id

    val committed: CommittedKey get() = CommittedKey(key, SignatureKind.WebAuthn, rpId)

    @IdentityInternalApi
    override suspend fun sign(layout: ByteArray): StatementSignature {
        val hash = StatementHash.of(layout)
        val authenticatorData = Sha256.digest(rpId.encodeToByteArray()) + byteArrayOf(0x01, 0, 0, 0, 0)
        val clientData = """{"type":"webauthn.get","challenge":"${WebAuthnSignature.challenge(hash)}","origin":"$origin"}""".encodeToByteArray()
        val raw = device.sign(authenticatorData + Sha256.digest(clientData))
        return WebAuthnSignature(rpId, authenticatorData, clientData, der(raw)).toStatementSignature(key)
    }

    private fun der(raw: ByteArray): ByteArray {
        fun integer(scalar: ByteArray): ByteArray {
            var magnitude = scalar.dropWhile { it == 0.toByte() }.toByteArray()
            if (magnitude.isEmpty()) magnitude = byteArrayOf(0)
            if (magnitude[0].toInt() and 0x80 != 0) magnitude = byteArrayOf(0) + magnitude
            return byteArrayOf(0x02, magnitude.size.toByte()) + magnitude
        }
        val body = integer(raw.copyOfRange(0, 32)) + integer(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}

/**
 * Holds in this store a new persona whose first key is a fresh one from [keys] and whose inception
 * commits a passkey over [passkey] under each of [rpIds], and each of [p256] as a P-256 key. It is
 * adopted here as a foreign inception would be, so nothing is recorded in its recovery index: a test
 * that records a method by hand ([PersonaStore.recordRecovery]) needs a persona that commits it.
 */
internal suspend fun PersonaStore.holdPasskeyPersona(
    keys: DeviceKeyStore,
    passkey: DidKey,
    rpIds: List<String>,
    scheme: KeyScheme,
    p256: List<DidKey> = emptyList(),
): StoredPersona {
    val first = keys.newPersonaKey()
    val salt = Random(4105).nextBytes(Inception.SALT_SIZE)
    val commitments = rpIds.map { Commitment.of(CommittedKey(passkey, SignatureKind.WebAuthn, it), salt) } +
        p256.map { Commitment.of(CommittedKey(it, SignatureKind.P256, rpId = ""), salt) }
    val layout = Inception.layout(first.id, first.sealingKey, commitments, salt)
    val signed = first.signNext(compose = { _, _ -> layout }, wire = { l, s -> PersonaStatementCodec.wire(l, listOf(s)) })
    val inception = PersonaStatement.decode(PersonaStatementCodec.wire(signed.layout, listOf(signed.signature))) as Inception
    return requireNotNull(adopt(first, requireNotNull(PersonaGraph.of(inception, scheme)) { "the inception does not verify" })) { "not adopted" }
}
