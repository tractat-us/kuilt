package us.tractat.kuilt.identity

/**
 * One entry of a copy's signer list: who signed, the signature's bytes (a number here; smaller is
 * smaller), and whether it verifies over the layout.
 */
internal data class ListedSignature(val signer: Int, val bytes: Long, val verifies: Boolean)

/** A copy as it arrives: the layout, with its proposer fixed inside it, and the listed signatures. */
internal data class WireCopy(val layout: RuleStatement<Int, Int>, val signatures: List<ListedSignature>)

/** What one replica keeps for one hash: the layout and the signatures it chose to store. */
internal data class StoredStatement(val layout: RuleStatement<Int, Int>, val signatures: List<ListedSignature>)

/** A replica's store: one [StoredStatement] per layout hash. */
internal typealias SignerStore = Map<Int, StoredStatement>

/** A merge that breaks ruling B on #3971, for property P12's positive controls. */
internal enum class MergeMutant {
    /** v1's old per-copy refusal applied after a union: a stored statement with a second signer is refused. */
    CoSignedCopyRefused,

    /** The first copy of a hash to arrive is stored whole and later copies are ignored; a stored second signer is refused. */
    FirstArrivalWins,

    /** Merge unions every verifying signature, a stranger's included; the engine still judges the proposer alone. */
    UnionKeepsStrangers,
}

/**
 * The checker's model of the merge v1 keeps for its single-signer kinds (ruling B on #3971): the
 * stored form of a statement is its layout plus the proposer's smallest verifying signature. A copy
 * with no verifying proposer signature changes nothing; every other entry is discarded, never a
 * reason to refuse. So the stored bytes depend only on the set of proposer signatures that verify,
 * not on the order or grouping copies arrive in, and a stranger can neither void a statement nor
 * grow it. [PersonaProperties.p12] runs every graph's copies through it; a [mutant] weakens it for
 * a control. Task 2.1's `PersonaGraph` merge is pinned to the same contract by its own tests.
 */
internal class SignerMerge(val mutant: MergeMutant? = null) {
    /** [store] after [copy] arrives. */
    fun receive(store: SignerStore, copy: WireCopy): SignerStore {
        val layout = copy.layout.layout()
        val verifying = copy.signatures.filter { it.verifies }
        // A copy with no verifying signature by its proposer is dropped whole and is evidence of nothing.
        if (verifying.none { it.signer == layout.proposer }) return store
        val had = store[layout.hash]
        val signatures = when (mutant) {
            null -> listOf(smallestByProposer(layout.proposer, verifying + had?.signatures.orEmpty()))
            MergeMutant.FirstArrivalWins -> return if (had != null) store else store + (layout.hash to StoredStatement(layout, smallestPerSigner(layout.proposer, verifying)))
            MergeMutant.CoSignedCopyRefused, MergeMutant.UnionKeepsStrangers -> smallestPerSigner(layout.proposer, verifying + had?.signatures.orEmpty())
        }
        return store + (layout.hash to StoredStatement(layout, signatures))
    }

    /** [into] after every statement [from] stores arrives as a copy: two replicas syncing. */
    fun sync(into: SignerStore, from: SignerStore): SignerStore =
        from.values.sortedBy { it.layout.hash }.fold(into) { s, stored -> receive(s, WireCopy(stored.layout, stored.signatures)) }

    /**
     * What the engine is handed from [store], in hash order: each stored layout, with its stored
     * signers other than the proposer as co-signers. The two refusing mutants refuse a stored
     * statement with a second signer here, as v1 once refused such a copy.
     */
    fun judged(store: SignerStore): List<RuleStatement<Int, Int>> = store.values.sortedBy { it.layout.hash }.mapNotNull { stored ->
        val coSigners = stored.signatures.map { it.signer }.toSet() - stored.layout.proposer
        val refuses = mutant == MergeMutant.CoSignedCopyRefused || mutant == MergeMutant.FirstArrivalWins
        if (refuses && coSigners.isNotEmpty()) null else withSigners(stored.layout, stored.layout.proposer, coSigners)
    }

    override fun toString(): String = mutant?.name ?: "SignerMerge"

    private fun smallestByProposer(proposer: Int, signatures: List<ListedSignature>): ListedSignature =
        signatures.filter { it.signer == proposer }.minBy { it.bytes }

    private fun smallestPerSigner(proposer: Int, signatures: List<ListedSignature>): List<ListedSignature> =
        signatures.groupBy { it.signer }.map { (_, own) -> own.minBy { it.bytes } }
            .sortedWith(compareBy<ListedSignature> { it.signer != proposer }.thenBy { it.signer })
}
