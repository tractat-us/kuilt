package us.tractat.kuilt.nw

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred

/**
 * The order of everything a seam writes on one link: its hello, then data, then its goodbye (#4369).
 *
 * A link has several writers: the loop that hears it open, the loop that reads it, and every caller of
 * `sendTo` and `broadcast`. The far end drops a link whose first frame is not a hello, and closes one after
 * its goodbye, so a frame written out of turn is lost. Each writer asks this class for its turn:
 *
 *  - **Whoever reaches the link first writes the hello.** [helloFirst] returns once the hello has been
 *    handed to the transport, whoever did it, and only then may the link be published. The wait is for that
 *    one write. It is never for the opened event, which a binding may drop.
 *  - **The last writer says goodbye.** A send is counted from [beginSend], in the critical section that
 *    chose this link, to the end of [send]. [retire] hands the goodbye to the caller when no send is in
 *    flight, and to the last of them otherwise.
 *  - **The later of the two goodbyes ends the drain.** Exactly one of [theirGoodbye] and [goodbyeWritten]
 *    returns `true`.
 *
 * The decisions do not suspend: each is one atomic step on [writes]. `NwLinkOrderLincheckTest` runs them
 * through their interleavings, and `docs/superpowers/formal/nw-link-order/` models the design.
 */
internal class NwLinkOrder {

    private enum class Hello { Unwritten, Writing, Written }

    private enum class Goodbye { NotDue, Owed, Writing, Written }

    private data class Writes(
        val hello: Hello = Hello.Unwritten,
        /** Sends that have chosen this link and not finished with it. */
        val sends: Int = 0,
        val goodbye: Goodbye = Goodbye.NotDue,
        val theirGoodbyeCame: Boolean = false,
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
    internal fun claimHello(): Boolean =
        step { if (it.hello == Hello.Unwritten) it.copy(hello = Hello.Writing) else it }
            .let { (before, _) -> before.hello == Hello.Unwritten }

    internal fun helloWritten() {
        step { it.copy(hello = Hello.Written) }
        helloDone.complete(Unit)
    }

    /** Whether the link may be published: our hello is ahead of anything that will now be sent on it. */
    internal val mayPublish: Boolean get() = writes.value.hello == Hello.Written

    // ── data ──────────────────────────────────────────────────────────────────

    /**
     * Count a send that has just chosen this link. Call it in the critical section that chose the link, so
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
    internal fun endSend(): Boolean =
        step {
            val left = it.sends - 1
            it.copy(sends = left, goodbye = if (left == 0 && it.goodbye == Goodbye.Owed) Goodbye.Writing else it.goodbye)
        }.let { (before, after) -> before.goodbye != after.goodbye }

    // ── the goodbye ───────────────────────────────────────────────────────────

    /**
     * No send will choose this link again. `true` if none is in flight, so the caller must now write the
     * goodbye and then call [goodbyeWritten]; `false` if the last of them will.
     */
    fun retire(): Boolean =
        step {
            check(it.goodbye == Goodbye.NotDue) { "a link is retired once: $it" }
            it.copy(goodbye = if (it.sends == 0) Goodbye.Writing else Goodbye.Owed)
        }.let { (_, after) -> after.goodbye == Goodbye.Writing }

    /** Our goodbye is on the link. `true` if the far end's came first, so the caller must end the drain. */
    fun goodbyeWritten(): Boolean =
        step { it.copy(goodbye = Goodbye.Written) }.let { (_, after) -> after.theirGoodbyeCame }

    /** The far end has written its last. `true` if we have too, so the caller must end the drain. */
    fun theirGoodbye(): Boolean =
        step { it.copy(theirGoodbyeCame = true) }.let { (_, after) -> after.goodbye == Goodbye.Written }

    /** Apply [change] atomically and return the state before it and after it. */
    private inline fun step(change: (Writes) -> Writes): Pair<Writes, Writes> {
        while (true) {
            val before = writes.value
            val after = change(before)
            if (writes.compareAndSet(before, after)) return before to after
        }
    }
}
