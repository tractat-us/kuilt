package us.tractat.kuilt.session

import us.tractat.kuilt.identity.Delegation
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.session.admit.AdmitMessage

/**
 * Where a room acting as an agent finds the word of the person it acts for.
 *
 * Ana's AI assistant joins a game as its own persona. Ana's device signed it a [Delegation], and the
 * assistant's app keeps that with the persona's statements Ana's device sent beside it. This hands
 * both to the room, which shows them to the host, so the host can tell the assistant is Ana's.
 *
 * [current] is asked each time the room answers a host's challenge: at the join, and at each
 * reconnect after it. So a renewed delegation is shown at the next one, and an app never hands the
 * room a fixed one that runs out. `null` shows none: the room joins as a plain persona. A call that
 * throws is logged and shows none, and so does a delegation to another persona than the room's own.
 *
 * **Answer from what the app already holds.** The room waits a quarter of its admit timeout, 7.5 seconds
 * by default, then shows none and logs it, so a source that never answers does not hold the join. It
 * waits by cancelling [current], so a call that blocks its thread is not bounded. Showing none costs an
 * agent more than its person's name: a host let it in as that person's agent, so without the delegation
 * its seat and its pass are not enough, and the host's policy is asked again.
 *
 * @sample us.tractat.kuilt.session.sampleJoinActingForAPerson
 */
public fun interface DelegationSource {
    /** The delegation to show now, or `null` for none. */
    public suspend fun current(): PresentedDelegation?

    public companion object {
        /** Shows none: a persona that acts for nobody. */
        public val None: DelegationSource = DelegationSource { null }
    }
}

/**
 * A [delegation] and the [personStatements] behind it: what an agent shows a host to be seen as acting
 * for the person who signed.
 *
 * [personStatements] are the person's, not the agent's: the path from the person's persona to the key
 * that signed. The person's device picks them with `PersonaGraph.proofFor` for that key, and sends
 * them with the delegation. Without them a host that never met the person cannot check the signer.
 *
 * @throws IllegalArgumentException when either is longer than one admission carries:
 *   [AdmitMessage.Proof.MAX_DELEGATION_BYTES] and, in all,
 *   [AdmitMessage.Proof.MAX_DELEGATION_STATEMENT_BYTES].
 */
public class PresentedDelegation(
    /** The person's word that this room's persona acts for them. */
    public val delegation: Delegation,
    personStatements: List<PersonaStatement>,
) {
    /** The person's statements, its path to the key that signed [delegation]. */
    public val personStatements: List<PersonaStatement> = personStatements.toList()

    init {
        val size = delegation.wire.size
        require(size <= AdmitMessage.Proof.MAX_DELEGATION_BYTES) {
            "a delegation is at most ${AdmitMessage.Proof.MAX_DELEGATION_BYTES} bytes, not $size"
        }
        val statements = this.personStatements.sumOf { it.wire.size.toLong() }
        require(statements <= AdmitMessage.Proof.MAX_DELEGATION_STATEMENT_BYTES) {
            "a person's statements come to at most ${AdmitMessage.Proof.MAX_DELEGATION_STATEMENT_BYTES} bytes, not $statements"
        }
    }

    override fun toString(): String = "PresentedDelegation($delegation, ${personStatements.size} statements)"
}
