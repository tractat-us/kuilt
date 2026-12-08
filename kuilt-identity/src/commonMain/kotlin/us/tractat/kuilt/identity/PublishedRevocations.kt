package us.tractat.kuilt.identity

/**
 * A person's signed list of the agents it stopped trusting, and from when: how a person's revocation
 * of a [Delegation] reaches the servers that check it.
 *
 * Ana gave her AI assistant a delegation that never runs out, and now she wants it gone. Her device
 * records a cutoff for the assistant's persona ([PersonaStore.revokeAgent]): every delegation Ana gave
 * it before that millisecond is void. The device then signs the whole list as one of these
 * ([PersonaStore.publishRevocations]), and the app carries it to each server the assistant acts on.
 * A server takes it with [PersonaCache.hear], and from then on [DelegationTrust] answers
 * [DelegationVerdict.Revoked] for those delegations.
 *
 * **What it says, and what it does not.** One cutoff per agent persona, as a [RevocationList] keeps
 * one per subject. A delegation to that agent issued before the cutoff is revoked; one issued at or
 * after it is not, so the person can delegate to the same agent again. An agent missing from the list
 * has no cutoff here. A list never undoes a cutoff: a verifier keeps the later of what it holds and
 * what it hears, so lists merge in any order, and an old list cannot bring a revoked agent back.
 *
 * **The wire form**, a `kuilt/revocations` layout, version `1`, then a 64-byte signature by
 * [issuer]'s [signer][GrantAuthority.signer] over the layout:
 *
 * | Field | Bytes |
 * |---|---|
 * | issuer | `0x02`, the signer's 33-byte compressed point, then the person persona's 32-byte inception hash: [GrantAuthority.Persona]'s encoding in a [Grant] |
 * | list | the ASCII magic `KRL`, `0x02`, then per agent `0x02`, `0x0020`, the agent persona's 32-byte inception hash and its cutoff as an 8-byte big-endian epoch millisecond, sorted by the hash's unsigned bytes, no repeats: a [RevocationList]'s stored v2 bytes, persona subjects only |
 *
 * An empty list is the four header bytes, and it is a statement too: it says "my revocations reach
 * you" (see [PersonaCache.hear]). [decode] refuses anything [issue] would not have written: a key
 * subject, a v1 list, entries out of order, a trailing byte.
 *
 * **Its signer** is any key valid for the person now, as for a delegation. A verifier merges a list
 * only while its signer is valid for the person, and [PersonaCache.hear] checks that.
 *
 * **Its size.** A verifier merges a list whose [wire] is at most [MAX_BYTES], 377 agents, and
 * nothing from a longer one. [PersonaStore.publishRevocations] keeps under it by leaving out the
 * cutoff of an agent once every delegation the store gave that agent has run out. A verifier also holds
 * no more than 377 cutoffs for one person across every list it hears from it.
 *
 * **Later versions.** Version 1 fixes two things for every later version of `kuilt/revocations`:
 * field 0 is the issuer, in the encoding above, and the layout is followed by a 64-byte signature by
 * that issuer's signer. What comes after field 0 is the later version's own. So a verifier that reads
 * only version 1 still knows whose a later list is, and checks its signer and its signature; a later
 * list from a key valid for the person then makes the person not heard ([HearOutcome.Unreadable]),
 * where ignoring it would let a revoked agent's long-lived delegation keep counting. A writer writes
 * version 1 whenever what it says fits version 1, as a host's stored revocation list keeps its first
 * version for keys alone, so a list reaches an older verifier as itself whenever it can.
 *
 * This cannot carry a change of signature scheme. A list signed by a post-quantum key would have an
 * issuer field and a signature this build cannot read, so it would be [HearOutcome.Malformed]: it
 * merges nothing and leaves the person heard as before. That cutover needs its own rule before it ships.
 *
 * Two lists are equal exactly when their wire bytes are.
 *
 * @sample us.tractat.kuilt.identity.samplePublishRevocations
 */
public class PublishedRevocations private constructor(
    /** The person whose list it is, and the key that signed it. */
    public val issuer: GrantAuthority.Persona,
    /** Each agent persona's cutoff, in the order the wire holds them. */
    public val cutoffs: Map<PersonaId, Long>,
    private val wireBytes: ByteArray,
) {
    /** A copy of the wire form: the signed layout, then the 64-byte signature. [decode] reads it back. */
    public val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * Whether the signature is [issuer]'s [signer][GrantAuthority.signer]'s, over exactly these bytes.
     * The signature alone: whether that key is still valid for the person is [PersonaCache.hear]'s
     * question.
     *
     * Never throws on a bad list. It throws [IllegalStateException] only when this platform's
     * cryptographic provider cannot run at all.
     */
    public suspend fun isSignedByIssuer(): Boolean = isSignedByIssuer(KeyScheme.P256)

    /** [isSignedByIssuer], checked in [scheme]. */
    @OptIn(IdentityInternalApi::class)
    internal suspend fun isSignedByIssuer(scheme: KeyScheme): Boolean = StatementCodec.isSignedBy(wireBytes, issuer.signer, scheme)

    override fun equals(other: Any?): Boolean = other is PublishedRevocations && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    override fun toString(): String = "PublishedRevocations(issuer=$issuer, cutoffs=${cutoffs.mapKeys { it.key.value }})"

    public companion object {
        /**
         * 16 KiB: the longest [wire] a verifier merges. A longer list merges nothing, and does not make
         * its person heard. It is the budget of a joiner's news (personas spec, Decided 32), and holds
         * about 377 agents.
         */
        public const val MAX_BYTES: Int = 16 * 1024

        /** A list's [wire] with no agent in it: the header, the issuer field, the bare `KRL\x02` and the signature. */
        private const val EMPTY_WIRE_BYTES = 158

        /** What one agent adds to [wire]: its arm, its hash's length, the hash and the cutoff. */
        private const val AGENT_BYTES = 43

        /**
         * 377: the most agents a list within [MAX_BYTES] holds. [PersonaStore.publishRevocations] signs
         * none longer, and a verifier holds no more cutoffs than this for one person
         * ([PersonaCache.hear]).
         */
        internal const val MAX_AGENTS = (MAX_BYTES - EMPTY_WIRE_BYTES) / AGENT_BYTES

        internal const val TAG = "kuilt/revocations"
        internal const val VERSION = 1
        private const val FIELD_COUNT = 2

        /**
         * [signer]'s list, in the name of [issuer], of [cutoffs]. [signer]'s key must be [issuer]'s
         * [signer][GrantAuthority.signer]. Says nothing of [MAX_BYTES]: the caller keeps under it.
         *
         * @throws IllegalArgumentException when [signer]'s key is not [issuer]'s signer, or [cutoffs]
         *   names [issuer]'s own persona.
         * @throws IllegalStateException when [signer] returns a signature that is not 64 bytes, or this
         *   platform's cryptographic provider cannot sign here.
         */
        internal suspend fun issue(signer: DeviceKey, issuer: GrantAuthority.Persona, cutoffs: Map<PersonaId, Long>): PublishedRevocations {
            require(signer.id == issuer.signer) {
                "the key that signs a revocation list must be its issuer's signer: ${signer.id.value} is not ${issuer.signer.value}"
            }
            require(issuer.persona !in cutoffs) { "a persona does not delegate to itself, so it has no cutoff of its own: ${issuer.persona}" }
            val list = RevocationListLayout.encodePersonas(cutoffs)
            val issuerField = with(Grant) { issuer.encode() }
            val layout = Layout.encode(TAG, VERSION, listOf(issuerField, list))
            val wire = StatementCodec.signed(signer, layout)
            return checkNotNull(decode(wire)) { "kuilt-identity: a revocation list it wrote does not read back" }
        }

        /**
         * The list [wire] holds, or `null` unless it is exactly a `kuilt/revocations` v1 layout that
         * [issue] could have written, followed by a 64-byte signature. The layout only: whether the
         * signature is good is [isSignedByIssuer]'s question. A [wire] of any size is read.
         */
        public fun decode(wire: ByteArray): PublishedRevocations? {
            val read = read(wire) ?: return null
            val cutoffs = read.cutoffs ?: return null
            return PublishedRevocations(read.issuer, cutoffs, read.wire)
        }

        /**
         * The outside of [wire]: its issuer, and its list when this build reads the list whole. `null`
         * unless the layout, the issuer and the signature's width are sound. A list a later build wrote,
         * with an arm this build does not know or under a later version, is [Read.cutoffs] `null`:
         * still signed, so a verifier can tell its person spoke, and fail closed (see
         * [PersonaCache.hear]). Of a later version only the tag and field 0 are read (*Later versions*).
         */
        internal fun read(wire: ByteArray): Read? {
            // One copy, taken first: what is parsed is what is kept, whatever the caller does to [wire] after.
            val bytes = wire.copyOf()
            val (layout, _) = Layout.split(bytes) ?: return null
            if (Layout.tagOrNull(layout) != TAG) return null
            val versionAt = Layout.U16_SIZE + TAG.length
            val version = layout[versionAt].toInt() and 0xFF
            if (version > VERSION) return laterIssuer(layout, versionAt + 1)?.let { Read(it, cutoffs = null, bytes) }
            val fields = Layout.decode(layout, TAG, VERSION, FIELD_COUNT) ?: return null
            val issuer = Grant.authorityOf(fields[0]) as? GrantAuthority.Persona ?: return null
            val cutoffs = RevocationListLayout.decodePersonas(fields[1])?.takeIf { issuer.persona !in it }
            return Read(issuer, cutoffs, bytes)
        }

        /** The issuer in field 0 of a later version's [layout], whose first field starts at [at]: the one part v1 froze. */
        private fun laterIssuer(layout: ByteArray, at: Int): GrantAuthority.Persona? {
            if (layout.size - at < Layout.U16_SIZE) return null
            val start = at + Layout.U16_SIZE
            val length = Layout.u16At(layout, at)
            if (layout.size - start < length) return null
            return Grant.authorityOf(layout.copyOfRange(start, start + length)) as? GrantAuthority.Persona
        }
    }

    /** What [read] makes of a wire: its [issuer], its [cutoffs] when this build reads them whole, and the bytes. */
    internal class Read(val issuer: GrantAuthority.Persona, val cutoffs: Map<PersonaId, Long>?, val wire: ByteArray) {
        @OptIn(IdentityInternalApi::class)
        suspend fun isSignedByIssuer(scheme: KeyScheme): Boolean = StatementCodec.isSignedBy(wire, issuer.signer, scheme)
    }
}
