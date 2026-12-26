package us.tractat.kuilt.nw

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred

/**
 * The order of everything a seam writes on one link: its hello, then data, then its goodbye (#4369).
 *
 * An [NwFrameType.Echo] (#4372) goes out between the hello and the goodbye, wherever the writer is. It is not data, so it
 * is not counted here: the writer that takes it is the one that writes the goodbye, and it writes the echo first.
 *
 * Three coroutines take part: the loop that hears the link open, the loop that reads it, and the link's one writer,
 * which writes everything on it (#4368). The far end drops a link whose first frame is not a hello, and closes one after
 * its goodbye, so a frame written out of turn is lost. So each asks this class for its turn:
 *
 *  - **Whoever reaches the link first writes the hello.** [helloFirst] returns once the hello has been
 *    handed to the transport, whoever did it, and only then may the link be published. The wait is for that
 *    one write. It is never for the opened event, which a binding may drop.
 *  - **The last send says goodbye.** A send is counted from [beginSend], in the critical section that
 *    took its frame off the queue, to the end of [send]. [retire] hands the goodbye to the caller when no send is in
 *    flight, and to the last of them otherwise.
 *  - **Whoever said goodbye first closes the link**, on reading the other's, which has everything the other
 *    wrote ahead of it. An end that read the far end's goodbye before writing its own leaves the close to the
 *    far end: closing over what it has just written could lose it. If the two crossed, neither end knows who
 *    was first, so both close. [theirGoodbye] and [goodbyeWritten] return `true` to the caller that must.
 *
 * Every decision is one atomic step on [writes]. `NwLinkOrderLincheckTest` runs them through their
 * interleavings, and `docs/superpowers/formal/nw-link-order/` models the design.
 */
internal class NwLinkOrder {

    private enum class Hello { Unwritten, Writing, Written }

    private enum class Goodbye { NotDue, Owed, Writing, Written }

    /** When the far end's goodbye came, measured against ours. */
    private enum class Theirs { NotCome, BeforeOurs, Crossed, AfterOurs }

    private data class Writes(
        val hello: Hello = Hello.Unwritten,
        /** Sends that have chosen this link and not finished with it. */
        val sends: Int = 0,
        val goodbye: Goodbye = Goodbye.NotDue,
        val theirs: Theirs = Theirs.NotCome,
    )

    private val writes = atomic(Writes())

    /** Completed by the hello's writer, however the write ends. */
    private val helloDone = CompletableDeferred<Unit>()

    // ── the hello ─────────────────────────────────────────────────────────────

    /**
     * Write our hello with [write] unless another coroutine has it. `false` if one has: this does not wait
     * for it.
     *
     * A [write] that throws, or is cancelled, counts as written. The transport refuses a frame only on a link
     * that is dead ([NwApi.send]), so the link's own teardown follows, and nobody must be left waiting.
     */
    suspend fun offerHello(write: suspend () -> Unit): Boolean {
        if (!claimHello()) return false
        try {
            write()
        } finally {
            helloWritten()
        }
        return true
    }

    /** Return once our hello has been written, writing it with [write] if nobody has it. The link may then be published. */
    suspend fun helloFirst(write: suspend () -> Unit) {
        if (!offerHello(write)) helloDone.await()
    }

    /** `true` for the one caller that must write the hello and then call [helloWritten]. */
    private fun claimHello(): Boolean =
        step { if (it.hello == Hello.Unwritten) it.copy(hello = Hello.Writing) else it }
            .let { (before, _) -> before.hello == Hello.Unwritten }

    private fun helloWritten() {
        step { it.copy(hello = Hello.Written) }
        helloDone.complete(Unit)
    }

    // ── data ──────────────────────────────────────────────────────────────────

    /**
     * Count a send whose frame has just been taken off the queue. Call it in the critical section that took it, so
     * that nobody can retire the link in between, and follow it with exactly one [send].
     */
    fun beginSend() {
        step {
            check(it.hello == Hello.Written && it.goodbye == Goodbye.NotDue) { "data out of turn on a link: $it" }
            it.copy(sends = it.sends + 1)
        }
    }

    /**
     * Run [write], the send [beginSend] counted. If the link was retired meanwhile and this was its last
     * send, call [onGoodbyeDue], whether [write] returned, threw or was cancelled.
     */
    suspend fun send(onGoodbyeDue: () -> Unit, write: suspend () -> Unit) {
        try {
            write()
        } finally {
            if (endSend()) onGoodbyeDue()
        }
    }

    /** `true` if the caller must now write the goodbye and then call [goodbyeWritten]. */
    private fun endSend(): Boolean =
        step {
            val left = it.sends - 1
            it.copy(sends = left, goodbye = if (left == 0 && it.goodbye == Goodbye.Owed) Goodbye.Writing else it.goodbye)
        }.let { (before, after) -> before.goodbye != after.goodbye }

    // ── the goodbye ───────────────────────────────────────────────────────────

    /**
     * No more frames will be queued on this link. `true` if none is in flight, so the caller must now write the
     * goodbye and then call [goodbyeWritten]; `false` if the last of them will.
     */
    fun retire(): Boolean =
        step {
            check(it.goodbye == Goodbye.NotDue) { "a link is retired once: $it" }
            it.copy(goodbye = if (it.sends == 0) Goodbye.Writing else Goodbye.Owed)
        }.let { (_, after) -> after.goodbye == Goodbye.Writing }

    /**
     * Our goodbye is on the link. `true` if the far end's came while we were writing it, so the caller must
     * close the link: the far end may be in the same position, and waiting for us.
     */
    fun goodbyeWritten(): Boolean =
        step { it.copy(goodbye = Goodbye.Written) }.let { (_, after) -> after.theirs == Theirs.Crossed }

    /** The far end has written its last. `true` if we had too, so the caller must close the link. */
    fun theirGoodbye(): Boolean =
        step {
            if (it.theirs != Theirs.NotCome) return@step it
            it.copy(
                theirs = when (it.goodbye) {
                    Goodbye.NotDue, Goodbye.Owed -> Theirs.BeforeOurs
                    Goodbye.Writing -> Theirs.Crossed
                    Goodbye.Written -> Theirs.AfterOurs
                },
            )
        }.let { (_, after) -> after.theirs == Theirs.AfterOurs }

    /** Whether everything the far end will ever write on this link has been read. */
    val theirTailIsIn: Boolean get() = writes.value.theirs != Theirs.NotCome

    /** Apply [change] atomically and return the state before it and after it. */
    private inline fun step(change: (Writes) -> Writes): Pair<Writes, Writes> {
        while (true) {
            val before = writes.value
            val after = change(before)
            if (writes.compareAndSet(before, after)) return before to after
        }
    }
}
