package us.tractat.kuilt.identity

/**
 * The delegation a [Grant] was given on: whose agent the host let in, and with which scopes.
 *
 * Ana's assistant is let into a room because it acts for Ana. The pass the host then gives it carries
 * this, inside the signed bytes, so the pass is good only while the assistant can still show that Ana
 * delegated the same scopes to it. Once Ana revokes the assistant, the pass alone lets nobody in, on
 * this host or on one that restarted and remembers nothing ([GrantTrust.verify]).
 *
 * It names the person and holds a hash of the scopes, so it can be compared with a delegation but not
 * read as one. The delegation itself is not here: a renewed one from the same person, for the same
 * scopes, is as good.
 *
 * Two are equal when the person and the scopes are.
 */
public class GrantBasis private constructor(
    /** The person whose delegation the agent showed. */
    public val person: PersonaId,
    private val scopes: StatementHash,
) {
    /** The basis of a pass given to an agent of [person] whose delegation held exactly [scopes]. */
    public constructor(person: PersonaId, scopes: Set<DelegatedScope>) :
        this(person, StatementHash.of(Delegation.scopeField(scopes.sorted())))

    /** The basis of a pass given on the delegation [verdict] found good. */
    public constructor(verdict: DelegationVerdict.Valid) : this(verdict.person, verdict.scopes)

    /** What a grant's parent field holds for this: [decode] reads it back. */
    internal fun encode(): ByteArray = byteArrayOf(ON_A_DELEGATION) + person.hashBytes() + scopes.bytesUnsafe()

    override fun equals(other: Any?): Boolean = other is GrantBasis && person == other.person && scopes == other.scopes

    override fun hashCode(): Int = 31 * person.hashCode() + scopes.hashCode()

    override fun toString(): String = "GrantBasis(person=$person)"

    internal companion object {
        /** The parent field's arm for this. `0x01` is a [Delegation]'s, a parent's layout hash. */
        private const val ON_A_DELEGATION: Byte = 0x02

        /** The basis [field] holds, or `null` unless it is exactly what [encode] writes for one. */
        fun decode(field: ByteArray): GrantBasis? {
            if (field.size != 1 + 2 * StatementHash.SIZE || field[0] != ON_A_DELEGATION) return null
            val scopesAt = 1 + StatementHash.SIZE
            return GrantBasis(PersonaId.of(StatementHash(field.copyOfRange(1, scopesAt))), StatementHash(field.copyOfRange(scopesAt, field.size)))
        }
    }
}
