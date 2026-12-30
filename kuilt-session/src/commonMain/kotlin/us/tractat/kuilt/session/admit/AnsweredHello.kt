package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.HostWelcomeV3
import us.tractat.kuilt.identity.PersonaId

/**
 * **Joiner only.** What this joiner answered from one sender for one of its Hellos, and whether that sender's
 * `Welcome` has admitted it.
 *
 * A host can read one Hello twice, and challenge each copy (#4917). The joiner answers both, and cannot
 * know which one the host will welcome it over: the challenges are signed side by side, so they may even arrive
 * the other way round. So it keeps them all, and the `Welcome` says which one it closes ([closedBy]).
 *
 * **One Hello admits once.** The challenges of one Hello share this record, so a `Welcome` over any of them
 * [closes][close] it for all: no other is taken, and no further challenge is answered.
 *
 * **At most [MAX_CHALLENGES] are kept, the newest.** Whoever can write the sender's peer id and has seen the Hello
 * can sign challenges for it, under any key. By signing that many after the real host's, he pushes that one out,
 * and the host's `Welcome` is then refused. The newest is the one to keep, since the host itself holds only the
 * challenge it opened last. It gives him nothing new: a `Reject` in the host's name is signed by nobody, and one is
 * enough to end the join.
 *
 * Not thread-safe: the room calls it under its lock.
 *
 * @param joinerNonce the Hello's.
 */
internal class AnsweredHello(joinerNonce: ByteArray) {
    private val joinerNonce = joinerNonce.copyOf()

    /** The challenges answered, the newest last. A new list on each change, so one read under the lock can be used after it. */
    var challenges: List<Challenge> = emptyList()
        private set

    /** Who signed [challenges]. */
    val signers: Set<ChallengeSigner> get() = challenges.mapTo(HashSet()) { ChallengeSigner(it.roomId, it.hostKey) }

    /** Whether a `Welcome` over one of [challenges] has been taken. */
    var isClosed: Boolean = false
        private set

    /** Whether this is about the Hello that said [nonce]. */
    fun answers(nonce: ByteArray): Boolean = joinerNonce.contentEquals(nonce)

    /** [challenge] is answered. The same one again takes no second place. */
    fun answered(challenge: Challenge) {
        require(answers(challenge.joinerNonce)) { "the challenge is for another Hello" }
        check(!isClosed) { "a Welcome already admitted this Hello" }
        challenges = (challenges.filterNot { it.isTheSameAs(challenge) } + challenge).takeLast(MAX_CHALLENGES)
    }

    /** A `Welcome` over one of [challenges] was taken. */
    fun close() {
        check(!isClosed) { "a Welcome already admitted this Hello" }
        isClosed = true
    }

    internal companion object {
        /** Two copies are what a joiner sends. The rest is for a host that leaves and returns while the join lasts. */
        const val MAX_CHALLENGES: Int = 8
    }
}

/** The key that signed a challenge, and the room it named: whoever signs a `Welcome` over it, or a statement, says the same two. */
internal data class ChallengeSigner(val roomId: String, val hostKey: DidKey)

/**
 * The one of these challenges that [welcome] says it closes, or the newest when it names none of them, for the check
 * of the `Welcome` to say what is wrong with it. Nothing is checked here.
 *
 * It is found by all that a host signs of itself, and not by its nonce alone: a stranger can sign a challenge of his
 * own that repeats the host's nonce, and must not hide the host's by it.
 */
internal fun List<Challenge>.closedBy(welcome: HostWelcomeV3?): Challenge =
    lastOrNull { welcome != null && it.isOf(welcome.hostNonce, welcome.hostKey, welcome.roomId, welcome.hostPersona) } ?: last()

private fun Challenge.isTheSameAs(other: Challenge): Boolean = isOf(other.hostNonce, other.hostKey, other.roomId, other.hostPersona)

private fun Challenge.isOf(hostNonce: ByteArray, hostKey: DidKey, roomId: String, hostPersona: PersonaId?): Boolean =
    this.hostNonce.contentEquals(hostNonce) && this.hostKey == hostKey && this.roomId == roomId && this.hostPersona == hostPersona
