package us.tractat.kuilt.identity

import us.tractat.kuilt.crdt.Dot
import kotlin.random.Random

/**
 * Where a persona's recovery method comes from: given the inception's salt, the method and the key
 * it signs with. A recovery key derived per persona (from a phrase the person wrote down, say) reads
 * the salt; a fixed one or a passkey ignores it.
 *
 * The persona commits to the method's key, blinded under the salt, as its kind: a
 * [RecordedRecovery.P256] key, or a [RecordedRecovery.Passkey] under its rpId. [PersonaStore.mint]
 * records each method in the same write as the inception, so a passkey's rpId is never left for the
 * app to record (#4105's guard reads it).
 *
 * [PersonaStore.mint] asks each source once per persona: it keeps the methods it was given before the
 * persona's key signs, and a retry, in this process or after a reload, finishes with those and asks
 * no source. The one window is before that first write: a mint whose first write failed asks again.
 * So a source that makes a passkey makes it once and gives it again, and an app retrying a mint
 * passes the same source object; a new one, or one after a reload, makes another passkey, which the
 * persona never commits to.
 *
 * @sample us.tractat.kuilt.identity.sampleForgetPersona
 * @sample us.tractat.kuilt.identity.sampleRecoveryMethods
 */
public fun interface RecoveryKeySource {
    /** The recovery method for the persona whose inception has [salt], a copy the source may keep. */
    public suspend fun methodFor(salt: ByteArray): RecordedRecovery
}

/**
 * What a write to a persona did: [Written], a statement signed and ready to merge and send, or
 * [Refused], a statement that was never signed because it would not count or would cut the writer
 * off. A refusal spends nothing: the key's next statement takes the seq this one would have.
 *
 * A [PersonaStore]'s recovery writes also refuse a statement that was signed and then did not
 * count when merged (a passkey's signature from the wrong page): nothing of it is kept, and a
 * recovery method keeps no counter to spend. The graph-level forms cannot tell, since only a merge
 * judges a signature: a [Written] statement of theirs that does not count is one [merge] refuses.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaWrites
 */
public sealed interface PersonaWrite<out S : PersonaStatement> {
    /**
     * The signed [statement], already kept as its key's head. Merge it into the graph and send it to
     * the persona's other devices.
     */
    public class Written<out S : PersonaStatement>(public val statement: S) : PersonaWrite<S> {
        override fun toString(): String = "Written($statement)"
    }

    /** Nothing that counts was signed, and nothing was kept, for [reason], which says what to do differently. */
    public class Refused(public val reason: String) : PersonaWrite<Nothing> {
        override fun toString(): String = "Refused($reason)"
    }
}

/**
 * A new persona whose first device is [first], committing to the recovery method each of [recovery]
 * gives for the persona's salt: its graph, holding the inception alone.
 *
 * The salt is [Inception.SALT_SIZE] bytes from [random]; it blinds the recovery commitments, so pass
 * a cryptographically secure source (cryptography-kotlin's `CryptographyRandom.Default`, or the
 * platform's own) outside a test. The inception is signed through [PersonaDeviceKey.signNext], so it
 * is [first]'s head before this returns, and it carries no time.
 *
 * @throws IllegalArgumentException when [first] has already signed a statement (a persona key incepts
 *   one persona, at its first seq), or a recovery source returns [first]'s own key: the first key is
 *   a device, never a recovery method. Nothing is signed or kept.
 * @throws IllegalStateException as [PersonaDeviceKey.signNext] does, or when the inception [first]
 *   signed does not verify in [scheme]. In that case the head is kept: [PersonaDeviceKey.lastSigned]
 *   holds it.
 */
public suspend fun incept(
    first: PersonaDeviceKey,
    recovery: List<RecoveryKeySource>,
    random: Random,
    scheme: KeyScheme = KeyScheme.P256,
): PersonaGraph = inceptWithMethods(first, recovery, random, scheme).graph

/** What [incept] made: the graph, and the recovery methods its inception commits to, one per key. */
internal class Incepted(val graph: PersonaGraph, val methods: List<RecordedRecovery>)

/** These methods as a recovery index keeps them: one per key, the first given, in `did:key` order. */
internal fun List<RecordedRecovery>.asIndex(): List<RecordedRecovery> = distinctBy { it.method }.sortedBy { it.method.value }

/**
 * What an inception will commit to, decided before any key signs it: its [salt] and the recovery
 * [methods] the sources gave for that salt, in the order given, with no repeats. A [PersonaStore]
 * keeps one per mint under way ([PersonaStoreLayout.PendingMint]), so a mint a crash or a reload cuts
 * short is finished with the methods it asked for, and no source is asked twice.
 */
internal class MintPlan(salt: ByteArray, methods: List<RecordedRecovery>) {
    private val saltBytes: ByteArray = salt.copyOf()

    val methods: List<RecordedRecovery> = methods.distinct()

    init {
        require(saltBytes.size == Inception.SALT_SIZE) { "an inception's salt is ${Inception.SALT_SIZE} bytes, not ${saltBytes.size}" }
    }

    /** A copy of the salt. */
    val salt: ByteArray get() = saltBytes.copyOf()

    /** The commitments the inception carries, as its layout orders them. */
    fun commitments(): List<Commitment> = methods.map { Commitment.of(it.committedKey(), saltBytes) }.distinct().sorted()

    /** Whether [inception] is the one this plan makes: its salt, and exactly these commitments. */
    fun matches(inception: Inception): Boolean = inception.salt.contentEquals(saltBytes) && inception.recoveryCommitments == commitments()

    override fun equals(other: Any?): Boolean = other is MintPlan && saltBytes.contentEquals(other.saltBytes) && methods == other.methods

    override fun hashCode(): Int = 31 * saltBytes.contentHashCode() + methods.hashCode()

    override fun toString(): String = "MintPlan(${methods.size} methods)"
}

/**
 * A salt from [random], and the method each of [recovery] gives for it: the plan [first]'s inception
 * will sign.
 *
 * @throws IllegalArgumentException when a source gives [first]'s own key: the first key is a device,
 *   never a recovery method.
 */
internal suspend fun planMint(first: DidKey, recovery: List<RecoveryKeySource>, random: Random): MintPlan {
    val salt = random.nextBytes(Inception.SALT_SIZE)
    val methods = recovery.map { source -> source.methodFor(salt.copyOf()) }
    require(methods.none { it.method == first }) { "the first key ${first.value} is a device, never a recovery method" }
    return MintPlan(salt, methods)
}

/** [incept], keeping the methods the sources gave, so a store can record them with the inception. */
internal suspend fun inceptWithMethods(
    first: PersonaDeviceKey,
    recovery: List<RecoveryKeySource>,
    random: Random,
    scheme: KeyScheme,
): Incepted = inceptFrom(first, planMint(first.id, recovery, random), scheme)

/** The inception [plan] decided, signed through [first] as [incept] signs one. */
internal suspend fun inceptFrom(first: PersonaDeviceKey, plan: MintPlan, scheme: KeyScheme): Incepted {
    require(plan.methods.none { it.method == first.id }) { "the first key ${first.id.value} is a device, never a recovery method" }
    val salt = plan.salt
    val layout = Inception.layout(first.id, first.sealingKey, plan.commitments(), salt)
    val signed = first.signNext(
        compose = { seq, prev ->
            require(seq == 1L && prev == null) { "persona key ${first.handle.value} has signed before, at seq ${seq - 1}; a key incepts one persona" }
            layout
        },
        wire = ::singleSignerWire,
    )
    val inception = PersonaStatement.decode(singleSignerWire(signed.layout, signed.signature)) as? Inception
        ?: throw IllegalStateException("kuilt-identity: the inception persona key ${first.handle.value} signed does not decode")
    val graph = PersonaGraph.of(inception, scheme)
        ?: throw IllegalStateException("kuilt-identity: the inception persona key ${first.handle.value} signed does not verify in $scheme")
    return Incepted(graph, plan.methods.asIndex())
}

/**
 * [by] endorses [key], whose sealing key is [sealingKey], at [rank]: [key] speaks for the persona
 * once the endorsement is merged.
 *
 * **Call [PersonaStore.endorse], not this.** This form reads the passkey guard's rpIds from
 * [recoveryIndex], whatever the caller passes, so an empty list or another persona's index signs the
 * endorsement the guard exists to refuse. The store reads its own graph and index for the persona,
 * and keeps the statement before returning it. This form is for tests and harnesses that build a
 * graph deliberately, and is behind [IdentityInternalApi] for that reason.
 *
 * Signed through [PersonaDeviceKey.signNext] from [by]'s [authority context][PersonaGraph.authorityContextAsDevice],
 * with [by] always read as a device. [Refused][PersonaWrite.Refused], with nothing signed, when the
 * persona is retired, [by] has no authority there (an ordinary device, a stranger, a device that cut
 * its own chain), [by] is the key behind a passkey of the persona's whose reveal counts here (#4066: its device role is
 * over, and what it signed would stand only in its own stale context), [key] is one of the persona's
 * recovery methods or the key behind one of its passkeys, or this graph does not hold [by]'s last
 * statement (merge [PersonaDeviceKey.lastSigned] first).
 *
 * **The passkey guard (#4105).** A passkey's commitment hides its key behind its rpId. The writer
 * refuses [key] when the persona commits a passkey over it under an rpId it knows
 * ([PersonaGraph.knownAsPasskey]): one in [recoveryIndex], this device's record of the persona's
 * recovery methods, or one a passkey signature in the graph carries, whether that statement counts
 * or not. A device that endorses a passkey's key and then signs with the passkey loses that key as a
 * device for good (#4066), and a theft that key answers stops being answered; the guard keeps an
 * honest app out of it. What it cannot see, a passkey this device never recorded under an rpId no
 * statement here shows, it does not refuse.
 *
 * @throws IllegalStateException as [PersonaDeviceKey.signNext] does.
 */
@IdentityInternalApi
public suspend fun PersonaGraph.endorse(
    by: PersonaDeviceKey,
    key: DidKey,
    sealingKey: PersonaSealingKey,
    rank: DeviceRank,
    recoveryIndex: Collection<RecordedRecovery>,
): PersonaWrite<Endorsement> {
    refusedForAuthority(by.id)?.let { return it }
    refusedEndorsee(key, recoveryIndex)?.let { return it }
    val causal = nextCausal(by.id)
    return signAsDevice(by, causal, Endorsement.layout(persona, causal, key, sealingKey, rank)) { it as? Endorsement }
}

/**
 * [by] revokes [key]: [key] no longer speaks for the persona, and its endorsements of other keys
 * fall with it, except of the keys in [keep] when [key] is the first key.
 *
 * On a persona this device holds, call [PersonaStore.revoke], which signs from the store's graph,
 * keeps the revocation before returning it, and names the hosts to tell. This form only signs:
 * merge what it returns.
 *
 * **A revocation always keeps the writer's own chain (#4010 ruling D).** Before signing, the
 * revocation is judged in the context it is signed from. When that would leave [by] without a
 * trusted chain, it is refused; when [key] is the first key, [keep] is first extended by the key
 * [by]'s own chain passes through, the first key's endorsee on it. [Written][PersonaWrite.Written]'s
 * statement shows the `keep` it was signed with.
 *
 * Also [Refused][PersonaWrite.Refused], with nothing signed, as [endorse] is, and when [key] is a
 * recovery method or [keep] names a key [by]'s context never mentions (rule 2).
 *
 * @throws IllegalStateException as [PersonaDeviceKey.signNext] does.
 */
public suspend fun PersonaGraph.revoke(
    by: PersonaDeviceKey,
    key: DidKey,
    keep: Set<DidKey> = emptySet(),
): PersonaWrite<Revocation> {
    refusedForAuthority(by.id)?.let { return it }
    if (namesARecoveryMethod(key)) return PersonaWrite.Refused("${key.value} is one of the persona's recovery methods, which nothing revokes")
    val causal = nextCausal(by.id)
    refusedKeep(causal.context, keep)?.let { return it }
    fun keepsChain(kept: Set<DidKey>): Boolean =
        trustedAfterRevoking(by.id, StatementHash.of(Revocation.layout(persona, causal, key, kept)), causal, key, kept)
    val kept = when {
        keepsChain(keep) -> keep
        key == inceptionStatement.firstKey -> firstKeyEndorsees(causal.context).map { keep + it }.firstOrNull(::keepsChain)
        else -> null
    } ?: return PersonaWrite.Refused("revoking ${key.value} would cut ${by.id.value}'s own chain, whatever it keeps")
    return signAsDevice(by, causal, Revocation.layout(persona, causal, key, kept)) { it as? Revocation }
}

/**
 * [by] retires the persona: once merged, no key speaks for it again.
 *
 * **Call [PersonaStore.retire], not this**, on a persona this device holds. This form only signs:
 * merging what it returns keeps the retirement and erases the passes, but the hosts those passes
 * came from are gone with them, so nothing can name the hosts to tell. The store reads them first
 * and answers them in [RetirementOutcome.Retired.hostsToTell], beside the recovery methods to offer.
 *
 * [Refused][PersonaWrite.Refused], with nothing signed, as [endorse] is, and whenever the inception
 * commits a recovery method: then only a recovery method retires the persona ([retireAsRecovery]),
 * so a stolen device cannot.
 *
 * @throws IllegalStateException as [PersonaDeviceKey.signNext] does.
 */
public suspend fun PersonaGraph.retire(by: PersonaDeviceKey): PersonaWrite<Retirement> {
    refusedForAuthority(by.id)?.let { return it }
    if (inceptionStatement.recoveryCommitments.isNotEmpty()) {
        return PersonaWrite.Refused("the persona commits a recovery method, so only a recovery method retires it")
    }
    val causal = nextCausal(by.id)
    return signAsDevice(by, causal, Retirement.layout(persona, causal)) { it as? Retirement }
}

/**
 * The recovery method [by] endorses [key] at [rank]: how a person who lost every device adds a new
 * one. Recovery-signed: the layout names [by] and carries no dot, so no counter is kept.
 *
 * **Call [PersonaStore.endorseAsRecovery], not this**, for the reason [endorse] gives: this form
 * trusts the caller's [recoveryIndex].
 *
 * [Refused][PersonaWrite.Refused] when the persona is retired, [by] is not a recovery method the
 * inception commits, or [key] is one, or is the key behind one of the persona's passkeys as
 * [endorse]'s guard knows it.
 *
 * @throws IllegalStateException when [by] cannot sign here.
 */
@IdentityInternalApi
public suspend fun PersonaGraph.endorseAsRecovery(
    by: StatementSigner,
    key: DidKey,
    sealingKey: PersonaSealingKey,
    rank: DeviceRank,
    recoveryIndex: Collection<RecordedRecovery>,
): PersonaWrite<Endorsement> {
    if (isRetired) return PersonaWrite.Refused(RETIRED)
    refusedEndorsee(key, recoveryIndex)?.let { return it }
    val causal = CausalFields.Recovery(by.key, recoveryContext(by.key))
    return signAsRecovery(by, Endorsement.layout(persona, causal, key, sealingKey, rank)) { it as? Endorsement }
}

/**
 * The recovery method [by] revokes [key], sparing [keep]'s endorsements by it when [key] is the
 * first key. A recovery method has no chain to cut, so [keep] is signed as given.
 *
 * On a persona this device holds, call [PersonaStore.revokeAsRecovery], which keeps the revocation
 * before returning it, refuses one that does not count, and names the hosts to tell. This form only
 * signs: merge what it returns.
 *
 * [Refused][PersonaWrite.Refused] as [endorseAsRecovery] is, and when [keep] names a key [by]'s
 * context never mentions. [Written][PersonaWrite.Written] means signed, not counted: check that
 * [merge] did not put the statement in [PersonaMerge.refused], as a passkey's signature from the
 * wrong page would be.
 *
 * @throws IllegalStateException when [by] cannot sign here.
 */
public suspend fun PersonaGraph.revokeAsRecovery(
    by: StatementSigner,
    key: DidKey,
    keep: Set<DidKey> = emptySet(),
): PersonaWrite<Revocation> {
    if (isRetired) return PersonaWrite.Refused(RETIRED)
    if (namesARecoveryMethod(key)) return PersonaWrite.Refused("${key.value} is one of the persona's recovery methods, which nothing revokes")
    val causal = CausalFields.Recovery(by.key, recoveryContext(by.key))
    refusedKeep(causal.context, keep)?.let { return it }
    return signAsRecovery(by, Revocation.layout(persona, causal, key, keep)) { it as? Revocation }
}

/**
 * The recovery method [by] retires the persona.
 *
 * **Call [PersonaStore.retireAsRecovery], not this**, for the reason [retire] gives: merging what
 * this returns erases the passes the hosts to tell are read from.
 *
 * [Refused][PersonaWrite.Refused] when the persona is already retired or [by] is not a recovery
 * method the inception commits. Unlike the store's form, a [Written][PersonaWrite.Written]
 * retirement here may still not count once merged.
 *
 * @throws IllegalStateException when [by] cannot sign here.
 */
public suspend fun PersonaGraph.retireAsRecovery(by: StatementSigner): PersonaWrite<Retirement> {
    if (isRetired) return PersonaWrite.Refused(RETIRED)
    val causal = CausalFields.Recovery(by.key, recoveryContext(by.key))
    return signAsRecovery(by, Retirement.layout(persona, causal)) { it as? Retirement }
}

private const val RETIRED = "the persona is retired; nothing is written to it again"

/**
 * Why [by] may not sign a device statement here, or `null` when it may: it needs authority as a
 * device in its own context ([PersonaGraph.hasAuthorityAsDevice]), and the persona must not be
 * retired. Both, since a device that never saw a retirement keeps authority in its own context.
 * [by] is judged as a device, never read as the recovery method a passkey over its key signs as: a
 * refused reveal leaves it a device (#4105). And [by] must not be the key behind a passkey whose
 * reveal counts here (#4066): a device statement from it would stand only in a context that leaves
 * the reveal out, so the writer refuses loudly rather than sign one.
 */
private fun PersonaGraph.refusedForAuthority(by: DidKey): PersonaWrite.Refused? = when {
    isRetired -> PersonaWrite.Refused(RETIRED)
    revealedAsRecovery(by) -> PersonaWrite.Refused(
        "${by.value} has revealed as one of the persona's recovery methods, so it never signs as a device again",
    )
    !hasAuthorityAsDevice(by) -> PersonaWrite.Refused("${by.value} has no authority to sign for this persona: it is not a trusted key in its own context")
    else -> null
}

/**
 * Why [key] may not be endorsed, or `null`: it is one of the persona's P-256 recovery methods, which
 * nothing endorses (rule 2), or the key behind one of its passkeys (#4105's guard), as far as the
 * writer can know it from the rpIds in [recoveryIndex] and in the graph's passkey signatures
 * ([PersonaGraph.knownAsPasskey]).
 */
private fun PersonaGraph.refusedEndorsee(key: DidKey, recoveryIndex: Collection<RecordedRecovery>): PersonaWrite.Refused? = when {
    namesARecoveryMethod(key) -> PersonaWrite.Refused("${key.value} is one of the persona's recovery methods, which nothing endorses")
    knownAsPasskey(key, recoveryIndex.filterIsInstance<RecordedRecovery.Passkey>().mapTo(HashSet()) { it.rpId }) -> PersonaWrite.Refused(
        "${key.value} is the key behind one of the persona's recovery passkeys, which is never endorsed as a device: " +
            "its passkey's first statement would end that device role for good (#4066)",
    )
    else -> null
}

/** Why [keep] may not be signed from [context], or `null`: every kept key must be one the context mentions (rule 2). */
private fun PersonaGraph.refusedKeep(context: List<ContextEntry>, keep: Set<DidKey>): PersonaWrite.Refused? {
    val unknown = keep - keepable(context)
    return if (unknown.isEmpty()) null else PersonaWrite.Refused("keep names keys the writer's context never mentions: ${unknown.map { it.value }}")
}

/**
 * [by]'s next device-signed causal fields: the dot after its last statement here, that statement as
 * `prev`, and its [device context][PersonaGraph.authorityContextAsDevice], which names its own previous statement and no other of its own.
 */
private fun PersonaGraph.nextCausal(by: DidKey): CausalFields.Device {
    val last = lastOf(by)
    val lastSeq = (last?.causal as? CausalFields.Device)?.dot?.seq ?: 0L
    val others = authorityContextAsDevice(by).filter { it.replica != by.replica || it.seq == 0L }
    val own = listOfNotNull(last?.let { ContextEntry(by.replica, lastSeq, it.hash) })
    return CausalFields.Device(Dot(by.replica, lastSeq + 1), last?.hash, others + own)
}

/**
 * Signs [layout], composed for [causal], through [by]'s [PersonaDeviceKey.signNext], and reads the
 * statement back. Refused, with nothing kept, when the key's head is not [causal]'s `prev`: this graph
 * is behind the key (merge its last statement first), or the key is behind this graph (a restore, or
 * a second process on the key), and signing at the key's seq would fork it knowingly.
 */
private suspend fun <S : PersonaStatement> signAsDevice(
    by: PersonaDeviceKey,
    causal: CausalFields.Device,
    layout: ByteArray,
    cast: (PersonaStatement?) -> S?,
): PersonaWrite<S> {
    val signed = try {
        by.signNext(
            compose = { seq, prev ->
                if (seq != causal.dot.seq || prev != causal.prev) throw HeadMismatch(seq, prev)
                layout
            },
            wire = ::singleSignerWire,
        )
    } catch (mismatch: HeadMismatch) {
        return PersonaWrite.Refused(
            "persona key ${by.handle.value} would sign at seq ${mismatch.seq} after ${mismatch.prev}, but this graph's last " +
                "statement by it is seq ${causal.dot.seq - 1} (${causal.prev}): merge its lastSigned() into the graph first",
        )
    }
    val statement = cast(PersonaStatement.decode(singleSignerWire(signed.layout, signed.signature)))
        ?: throw IllegalStateException("kuilt-identity: the statement persona key ${by.handle.value} signed does not decode")
    return PersonaWrite.Written(statement)
}

/**
 * Signs [layout] with recovery method [by] and reads the statement back. Refused when [by]'s
 * signature does not reveal a recovery method the inception commits, or reveals the first key
 * (#4025): the statement would not count.
 */
private suspend fun <S : PersonaStatement> PersonaGraph.signAsRecovery(
    by: StatementSigner,
    layout: ByteArray,
    cast: (PersonaStatement?) -> S?,
): PersonaWrite<S> {
    val signature = by.sign(layout)
    check(signature.signer == by.key) { "kuilt-identity: ${by.key.value} returned a signature naming ${signature.signer.value}" }
    val inception = inceptionStatement
    if (inception.recoveryCommitmentOpenedBy(signature.committedKey()) == null) {
        return PersonaWrite.Refused("${by.key.value} is not a recovery method this persona commits to, and the first key never is one")
    }
    val statement = cast(PersonaStatement.decode(singleSignerWire(layout, signature)))
        ?: throw IllegalStateException("kuilt-identity: the statement recovery method ${by.key.value} signed does not decode")
    return PersonaWrite.Written(statement)
}

private fun singleSignerWire(layout: ByteArray, signature: StatementSignature): ByteArray = PersonaStatementCodec.wire(layout, listOf(signature))

/** A key whose head is not the one the writer composed for; caught in [signAsDevice], never escapes. */
private class HeadMismatch(val seq: Long, val prev: StatementHash?) : Exception("head mismatch at seq $seq")
