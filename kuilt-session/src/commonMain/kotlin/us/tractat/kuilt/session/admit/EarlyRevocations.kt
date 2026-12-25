package us.tractat.kuilt.session.admit

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PublishedRevocations

/** A person's published revocation [list], and the [statements] about the person that prove its signer. */
internal class EarlyList(val list: PublishedRevocations, val statements: List<PersonaStatement>)

/**
 * The revocation lists a host heard too early: from a person whose agent it is deciding about, and whom it
 * does not hold yet (#4458).
 *
 * Ana's assistant knocks, and the host's policy takes a moment. Meanwhile Ana's phone shows the list that
 * revokes the assistant, and is itself refused. The host's persona cache keeps nothing about Ana before an
 * agent of hers is let in, so the list would be lost, and the assistant seated. It waits here instead, and
 * the room replays it once it holds Ana.
 *
 * Nothing here pins or judges anyone, and the caller keeps only a list it has checked is the person's own.
 * What a stranger can make the host keep is bounded:
 * - **Only an awaited person's lists are kept**: one named by a delegation the host found good, whose
 *   exchange is still running. There is one entry per fabric sender, as in [PendingChallenges], and the
 *   exchange ends it with [done]. A person's lists go with the last exchange that names the person.
 * - **At most [MAX_LISTS] lists per person**, so nobody uses up another person's room. One that [covers]
 *   another by the same signer replaces it, and one already covered is not kept: a device's newer list
 *   normally covers its older ones. When none can go, the new one is dropped, never a kept one. So
 *   whoever holds a key of the person's can fill the person's own room, and nobody else's.
 *
 * Thread-safe: every operation runs under one lock, and none suspends or calls out.
 */
internal class EarlyRevocations {
    private class Awaited(val generation: Long, val person: PersonaId)

    private val lock = reentrantLock()

    // Both guarded by [lock].
    private val awaited = HashMap<PeerId, Awaited>()
    private val lists = HashMap<PersonaId, List<EarlyList>>()

    /** How many lists are kept, for everyone. For tests. */
    val retained: Int get() = lock.withLock { lists.values.sumOf { it.size } }

    /**
     * [sender]'s exchange [generation] shows a good delegation from [person]. It replaces an older exchange of
     * the sender, and changes nothing when a newer one is here. An agent that knocks again while the policy
     * decides keeps the lists its first knock was waiting with.
     */
    fun await(sender: PeerId, generation: Long, person: PersonaId) {
        lock.withLock {
            val current = awaited[sender]
            if (current != null && current.generation > generation) return@withLock
            awaited[sender] = Awaited(generation, person)
            dropUnawaited()
        }
    }

    /** [sender]'s exchange [generation] is over, however it ended. A newer one is left alone. */
    fun done(sender: PeerId, generation: Long) {
        lock.withLock {
            if (awaited[sender]?.generation != generation) return@withLock
            awaited.remove(sender)
            dropUnawaited()
        }
    }

    /** Whether an exchange in progress shows a delegation from [person]. */
    fun isAwaited(person: PersonaId): Boolean = lock.withLock { awaits(person) }

    /** Keeps [early] while its person is awaited. False when it was dropped: nobody awaits the person, or there is no room. */
    fun keep(early: EarlyList): Boolean = lock.withLock {
        val person = early.list.issuer.persona
        if (!awaits(person)) return@withLock false
        val held = lists[person].orEmpty()
        if (held.any { it.list.covers(early.list) }) return@withLock true
        val others = held.filterNot { early.list.covers(it.list) }
        if (others.size >= MAX_LISTS) return@withLock false
        lists[person] = others + early
        true
    }

    /** The lists kept for [person]. They stay until no exchange awaits the person. */
    fun of(person: PersonaId): List<EarlyList> = lock.withLock { lists[person].orEmpty() }

    /** Call under [lock]. */
    private fun awaits(person: PersonaId): Boolean = awaited.values.any { it.person == person }

    /** Call under [lock]. */
    private fun dropUnawaited() {
        lists.keys.retainAll(awaited.values.map { it.person }.toSet())
    }

    /**
     * Whether this list, by the same signer, says everything [other] does: each agent [other] cuts off is cut
     * off here as late or later. Only the same signer, since a signer good on what its device showed may turn
     * out revoked once the person is held, and must not have taken a good signer's list with it.
     */
    private fun PublishedRevocations.covers(other: PublishedRevocations): Boolean =
        issuer == other.issuer && other.cutoffs.all { (agent, cutoff) -> (cutoffs[agent] ?: return@all false) >= cutoff }

    companion object {
        /**
         * Four: room for a few devices of one person whose lists each say something the others do not. Each
         * is at most [PublishedRevocations.MAX_BYTES], beside statements a `Proof` had room for.
         */
        const val MAX_LISTS: Int = 4
    }
}
