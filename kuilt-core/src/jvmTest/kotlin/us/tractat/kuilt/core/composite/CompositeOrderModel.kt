package us.tractat.kuilt.core.composite

/** How a sender numbers its frames for one receiver. */
internal enum class Numbers {
    /** One count over everything it sends, to anybody. */
    ONE_COUNT_FOR_ALL,

    /** One count of broadcasts and one of `sendTo`s to this receiver. */
    TWO_COUNTS,

    /** One count of the frames meant for this receiver. */
    PER_RECEIVER,
}

/**
 * One sender, one receiver X, and two plies, searched exhaustively.
 *
 * The sender makes up to a given number of calls: a broadcast, a `sendTo` X, or a `sendTo` somebody else. At most
 * one call is cancelled, one link is lost and one is attached, at any moment. A lost link that is attached again
 * is a redial.
 *
 * A link is first in, first out. A copy waits in [Link.offers] until the ply takes it, then in [Link.wire] until
 * X reads it. Any copy may stay in either for ever, which is what a stalled ply is. A lost link loses all that it
 * held, and each end learns of the loss in its own time.
 *
 * Left out: a buffer limit (nothing here holds more than the calls), two calls at once, restarts, and a hostile
 * sender.
 *
 * @property ghosts whether a link may still deliver after the sender has let go of it, if X has heard nothing on it
 *   yet, not even its opening. X cannot know to wait for that one.
 */
internal class CompositeOrderModel(private val rules: Rules, private val ghosts: Boolean = false) {
    /**
     * @property sendToOnEveryPly or on the first ply that is up.
     * @property giveUp whether X stops waiting for a number that no ply can still bring. Without it X takes the
     *   first number it hears as its start, and waits.
     * @property announcesPlies whether the sender tells X which plies it is using. Without it X goes by those it
     *   has heard from.
     */
    data class Rules(
        val numbers: Numbers,
        val sendToOnEveryPly: Boolean,
        val giveUp: Boolean,
        val announcesPlies: Boolean,
    ) {
        companion object {
            val today = Rules(Numbers.ONE_COUNT_FOR_ALL, sendToOnEveryPly = false, giveUp = false, announcesPlies = false)
            val designed = Rules(Numbers.PER_RECEIVER, sendToOnEveryPly = true, giveUp = true, announcesPlies = true)
        }
    }

    enum class Broken {
        TWICE,
        REORDERED,

        /** A ply brought X a frame it had not had, and X threw it away. */
        DROPPED,

        /** Every copy is accounted for and X still holds a frame back. */
        STUCK,

        /** X has all the frames from one ply that has carried everything, and still waits for the other. */
        HELD_BY_A_SLOW_PLY,
    }

    private enum class Call { BROADCAST, TO_X, TO_OTHER }

    private sealed interface Item

    /** The number in [stream], and which [call] it is. */
    private data class Frame(val call: Int, val stream: Int, val number: Int) : Item

    /** Opens a link, and is sent again on all of them when [plies] changes. */
    private data class Announce(val change: Int, val plies: Set<Int>, val from: Int) : Item

    private data class Link(
        val id: Int,
        val ply: Int,
        val from: Int,
        val offers: List<Item>,
        val wire: List<Item> = emptyList(),
        val senderUp: Boolean = true,
        val receiverUp: Boolean = true,
    )

    private data class Receiver(
        val heard: List<Int> = emptyList(),
        val next: Map<Int, Int> = emptyMap(),
        val held: Set<Frame> = emptySet(),
        /** How far each link this receiver has heard from has got. */
        val passed: Map<Int, Int> = emptyMap(),
        val gone: Set<Int> = emptySet(),
        val change: Int = -1,
        val plies: Set<Int> = emptySet(),
    )

    private data class State(
        val calls: List<Call> = emptyList(),
        val links: List<Link>,
        val x: Receiver = Receiver(),
        val change: Int = 0,
        val cancelled: Boolean = false,
        val lost: Boolean = false,
        val attached: Boolean = false,
    )

    class Found(val states: Int, val broken: Map<Broken, String>, val everyKindOfEvent: Boolean) {
        override fun toString(): String = "$states states, broken: $broken"
    }

    private class Step(val name: String, val state: State)

    private val broken = mutableMapOf<Broken, String>()
    private val events = mutableSetOf<String>()
    private val path = ArrayDeque<String>()
    private val seen = LongSet()
    private var steady = false

    /** Searches all of it. With [steady], nothing is cancelled, lost or attached along the way. */
    fun explore(maxCalls: Int, steady: Boolean = false): Found {
        this.steady = steady
        for (plies in listOf(listOf(0), listOf(0, 1))) {
            search(plies.fold(State(links = emptyList())) { state, ply -> attach(state, ply) }, maxCalls)
        }
        return Found(seen.size, broken.toMap(), events == EVENTS)
    }

    private fun search(state: State, maxCalls: Int) {
        if (!seen.add(state.fingerprint())) return
        for (step in steps(state, maxCalls)) {
            events += step.name.substringBefore(' ')
            path.addLast(step.name)
            faults(state, step.state).forEach { fault -> broken.getOrPut(fault) { path.joinToString(" → ") } }
            search(step.state, maxCalls)
            path.removeLast()
        }
    }

    /** 64 bits and not the state, to fit in a test's memory. Two states that share one would hide the second. */
    private fun State.fingerprint(): Long {
        var hash = 1125899906842597L
        for (char in toString()) hash = (hash xor char.code.toLong()) * 1099511628211L
        return hash xor (hash ushr 32)
    }

    private fun steps(s: State, maxCalls: Int): List<Step> = buildList {
        if (s.calls.size < maxCalls && s.links.any { it.senderUp }) {
            calls.forEach { add(Step("call $it", call(s, it))) }
        }
        for ((i, link) in s.links.withIndex()) {
            val item = link.offers.firstOrNull()
            if (link.senderUp && item != null) {
                val wire = if (link.receiverUp) link.wire + item else emptyList()
                add(Step("take L${link.id} $item", s.with(i, link.copy(offers = link.offers.drop(1), wire = wire))))
            }
            val arrived = link.wire.firstOrNull()
            if (link.receiverUp && arrived != null) {
                val read = s.with(i, link.copy(wire = link.wire.drop(1)))
                add(Step("read L${link.id} $arrived", read.copy(x = receive(s.x, link.id, arrived))))
            }
            if (steady) continue
            // Either end can lose it first, and the other notices later.
            if (link.receiverUp && (!s.lost || !link.senderUp)) {
                val x = s.x.copy(gone = s.x.gone + link.id)
                add(Step("receiver-loses L${link.id}", s.with(i, link.copy(receiverUp = false, wire = emptyList())).copy(x = drain(x), lost = true)))
            }
            if (link.senderUp && (!s.lost || !link.receiverUp)) {
                val open = link.receiverUp && (ghosts || link.id in s.x.passed)
                val left = link.copy(senderUp = false, offers = emptyList(), receiverUp = open, wire = if (open) link.wire else emptyList())
                add(Step("sender-loses L${link.id}", announce(s.with(i, left).copy(lost = true))))
            }
        }
        if (steady) return@buildList
        if (!s.attached) {
            for (ply in 0..1) if (s.links.none { it.ply == ply && it.senderUp }) add(Step("attach ply $ply", attach(s, ply).copy(attached = true)))
        }
        if (!s.cancelled) {
            for (call in s.calls.indices) {
                if (s.links.none { link -> link.offers.any { it is Frame && it.call == call } }) continue
                val links = s.links.map { link -> link.copy(offers = link.offers.filterNot { it is Frame && it.call == call }) }
                add(Step("cancel $call", s.copy(links = links, cancelled = true)))
            }
        }
    }

    /** Under the other two numberings a `sendTo` somebody else takes no number that X sees, so to X it is nothing. */
    private val calls = if (rules.numbers == Numbers.ONE_COUNT_FOR_ALL) Call.entries else Call.entries - Call.TO_OTHER

    // ── the sender ──────────────────────────────────────────────────────────

    private fun Call.stream(): Int = if (rules.numbers == Numbers.TWO_COUNTS && this == Call.TO_X) 1 else 0

    private fun nextNumber(s: State, call: Call): Int = when (rules.numbers) {
        Numbers.ONE_COUNT_FOR_ALL -> s.calls.size
        Numbers.TWO_COUNTS -> s.calls.count { it == call }
        Numbers.PER_RECEIVER -> s.calls.count { it != Call.TO_OTHER }
    }

    private fun call(s: State, call: Call): State {
        val called = s.copy(calls = s.calls + call)
        if (call == Call.TO_OTHER) return called
        val frame = Frame(s.calls.size, call.stream(), nextNumber(s, call))
        val first = s.links.first { it.senderUp }.id
        val everywhere = call == Call.BROADCAST || rules.sendToOnEveryPly
        return called.copy(
            links = s.links.map { if (it.senderUp && (everywhere || it.id == first)) it.copy(offers = it.offers + frame) else it },
        )
    }

    private fun attach(s: State, ply: Int): State =
        announce(s.copy(links = s.links + Link(s.links.size, ply, from = nextNumber(s, Call.BROADCAST), offers = emptyList())))

    private fun announce(s: State): State {
        val plies = s.links.filter { it.senderUp }.map { it.id }.toSet()
        return s.copy(
            change = s.change + 1,
            links = s.links.map { if (it.senderUp) it.copy(offers = it.offers + Announce(s.change, plies, it.from)) else it },
        )
    }

    // ── the receiver ────────────────────────────────────────────────────────

    private fun receive(x: Receiver, link: Int, item: Item): Receiver = when (item) {
        is Announce -> {
            val heard = x.copy(passed = x.passed + (link to maxOf(x.passed[link] ?: -1, item.from - 1)))
            drain(if (item.change > x.change) heard.copy(change = item.change, plies = item.plies) else heard)
        }
        is Frame -> {
            val number = item.number
            val heard = x.copy(passed = x.passed + (link to number))
            val next = x.next[item.stream] ?: if (rules.giveUp) 0 else number
            drain(if (number < next) heard else heard.copy(held = heard.held + item, next = heard.next + (item.stream to next)))
        }
    }

    private fun drain(start: Receiver): Receiver {
        var x = start
        while (true) {
            val stream = x.held.map { it.stream }.distinct().firstOrNull { ready(x, it) } ?: return x
            val next = x.next.getValue(stream)
            val frame = x.held.firstOrNull { it.stream == stream && it.number == next }
            x = x.copy(next = x.next + (stream to next + 1))
            if (frame != null) x = x.copy(held = x.held - frame, heard = x.heard + frame.call)
        }
    }

    /** Whether the next number of [stream] is here, or can be given up. */
    private fun ready(x: Receiver, stream: Int): Boolean {
        val next = x.next.getValue(stream)
        if (x.held.any { it.stream == stream && it.number == next }) return true
        if (!rules.giveUp) return false
        // Those X has heard from count even when the sender has let go of them: what they had taken may still arrive.
        val plies = if (rules.announcesPlies) x.plies + x.passed.keys else x.passed.keys
        return plies.all { it in x.gone || (x.passed[it] ?: -1) >= next }
    }

    // ── what must hold ──────────────────────────────────────────────────────

    private fun faults(before: State, after: State): List<Broken> = buildList {
        val x = after.x
        if (x.heard.distinct().size != x.heard.size) add(Broken.TWICE)
        if (x.heard != x.heard.sorted()) add(Broken.REORDERED)
        val read = before.links.indices.firstOrNull { before.links[it].wire.size > after.links[it].wire.size && after.links[it].receiverUp }
            ?.let { before.links[it].wire.first() as? Frame }
        if (read != null && read.call !in x.heard && read !in x.held) add(Broken.DROPPED)
        val settled = after.links.all { it.offers.isEmpty() && it.wire.isEmpty() && it.senderUp == it.receiverUp }
        if (settled && x.held.isNotEmpty()) add(Broken.STUCK)
        val meant = after.calls.indices.filter { after.calls[it] != Call.TO_OTHER }
        val carriedAll = after.links.any { it.id in x.passed && it.from == 0 && it.senderUp && it.receiverUp && it.offers.isEmpty() && it.wire.isEmpty() }
        if (carriedAll && !after.cancelled && !after.lost && x.heard != meant && x.held.isNotEmpty()) add(Broken.HELD_BY_A_SLOW_PLY)
    }

    private fun State.with(i: Int, link: Link): State = copy(links = links.toMutableList().also { it[i] = link })

    private companion object {
        val EVENTS = setOf("call", "take", "read", "receiver-loses", "sender-loses", "attach", "cancel")
    }
}

/** An open-addressing set of longs: a `HashSet` boxes each one, at some eight times the memory. */
private class LongSet {
    private var slots = LongArray(1 shl 16)
    var size = 0
        private set

    /** Whether [value] was new. */
    fun add(value: Long): Boolean {
        val key = if (value == 0L) 1L else value
        if (size * 2 >= slots.size) {
            val old = slots
            slots = LongArray(old.size * 2)
            old.forEach { if (it != 0L) slots[slotOf(it)] = it }
        }
        val slot = slotOf(key)
        if (slots[slot] == key) return false
        slots[slot] = key
        size++
        return true
    }

    private fun slotOf(key: Long): Int {
        var slot = ((key xor (key ushr 29)) and (slots.size - 1).toLong()).toInt()
        while (slots[slot] != 0L && slots[slot] != key) slot = (slot + 1) and (slots.size - 1)
        return slot
    }
}
