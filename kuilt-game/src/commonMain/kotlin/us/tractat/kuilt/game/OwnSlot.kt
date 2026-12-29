package us.tractat.kuilt.game

import us.tractat.kuilt.crdt.EphemeralEntry
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import kotlin.random.Random

/**
 * What one [GamePresence] has declared under [replica], and what it writes there next.
 *
 * **Every member is called in the Quilter's locked section**, with the board that the write lands on. So no other
 * declaration can come between what this reads and what it writes. [random] is used there only as well.
 */
internal class OwnSlot(private val replica: ReplicaId, private val random: Random) {
    /** What this instance last declared, a vacate aside, or `null` before it has declared anything. */
    private var standing: String? = null

    /** The last entry this instance wrote, a vacate included. */
    private var last: EphemeralEntry<String>? = null

    /** How many old entries this instance has answered. */
    private var answers = 0

    private class Attempt(val entry: EphemeralEntry<String>, val isAnswer: Boolean)

    private var attempt: Attempt? = null

    /** The value of the last entry this instance wrote, a vacate included. For [declare]'s `next`, as [says] is. */
    val lastValue: String? get() = last?.value

    /** Put what [next] says in the slot, or nothing if it says `null`. */
    fun declare(board: EphemeralMap<String>, now: Long, next: () -> String?): Patch<EphemeralMap<String>>? {
        settle(board)
        return next()?.let { write(board, it, now) }
    }

    /**
     * Decides whether the last [write] took place.
     *
     * The write itself comes after the section has said what to write, and it can be refused, as one that is too large for the
     * connection is. Then the board is as it was, and what was refused must not be declared again as an answer. An attempt is always
     * above the slot's count, so it took place if the slot has reached it.
     *
     * After a refused write an old entry with a higher count can arrive first, and then the attempt counts as made though
     * no board ever held it. That is right: it is the last thing the app asked for, and the answer to the old entry says it.
     */
    private fun settle(board: EphemeralMap<String>) {
        val made = attempt ?: return
        attempt = null
        val reached = board.entries[replica]?.clock ?: return
        if (reached < made.entry.clock) return
        last = made.entry
        if (made.entry.value != VACATE_DECLARED) standing = made.entry.value
        if (made.isAnswer) answers++
    }

    /**
     * Whether the slot holds [value] and this instance wrote it. An earlier instance's entry with the same value does not count: what
     * this instance says next goes by its own last entry.
     */
    fun says(board: EphemeralMap<String>, value: String): Boolean = last?.value == value && board.entries[replica] == last

    /**
     * Put [value] in the slot, above what is there. Its count is [now]. If the slot's is not behind that, it is a random step above
     * the slot's, up to a second.
     *
     * With a step of one, two runs that both meet one old entry, on boards that are apart, would write the same count, and each
     * board would keep its own for good. One of the two may be dead by then.
     */
    private fun write(board: EphemeralMap<String>, value: String, now: Long, isAnswer: Boolean = false): Patch<EphemeralMap<String>>? {
        val held = board.entries[replica]?.clock ?: 0L
        val count = when {
            now > held -> now
            // Any peer can write any slot (#3080). Nothing goes above the highest count, and one more would wrap.
            held == Long.MAX_VALUE -> return null
            else -> held + 1 + random.nextLong(minOf(MAX_STEP, Long.MAX_VALUE - held))
        }
        attempt = Attempt(EphemeralEntry(value, count), isAnswer)
        return Patch(board.put(replica, value, count))
    }

    /**
     * Declare again what this instance last declared, if the slot holds something else: an earlier instance's entry, or one that
     * another peer wrote.
     * - **A vacate** is answered each time (#3684). An instance that has left does not answer, so two instances cannot go on for ever.
     * - **Anything else** is answered [MAX_ANSWERS] times in all (#4828). Two live instances under one id take each other's entries
     *   for old ones. The limit brings them to rest. With as many answers left to each, the one whose first entry had
     *   the higher count has the last word. That is the one that declared later, unless its clock was behind and it
     *   had not met the other's entry yet.
     */
    fun answer(board: EphemeralMap<String>, now: Long): Patch<EphemeralMap<String>>? {
        settle(board)
        val slot = board.entries[replica]
        val mine = standing ?: return null
        return when {
            slot == null || slot == last || slot.value == mine -> null
            slot.value == VACATE_DECLARED -> write(board, mine, now)
            answers >= MAX_ANSWERS -> null
            else -> write(board, mine, now, isAnswer = true)
        }
    }

    internal companion object {
        /** One would be used up by the first of two old entries, and the second would then stay. */
        const val MAX_ANSWERS = 4

        /** A second, in the microseconds of a count. */
        const val MAX_STEP = 1_000_000L
    }
}
