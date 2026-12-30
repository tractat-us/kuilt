package us.tractat.kuilt.session.admit

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import kotlin.concurrent.Volatile
import kotlin.time.Instant

/**
 * The host's table of challenges it has sent and not yet seen answered: one entry per fabric sender.
 *
 * When a joiner says Hello, the host challenges it and must remember what it asked — the Hello and the
 * nonce it chose — until the joiner's Proof comes back. This table is that memory, and it is kept small
 * on purpose:
 *
 * - **One entry per fabric sender.** A newer Hello from the same sender overwrites the older entry, unless
 *   it is a copy of the Hello whose proof the host is deciding on ([repeats]).
 *   The key is the sender the fabric reports, never an id a frame claims, so a bystander can only ever
 *   overwrite its own entry and cannot lock a member out by flooding Hellos in that member's name.
 * - **Each entry expires at its deadline** (the room sets it from `admitTimeout`, and [extend]s it while the link
 *   still moves, until the proof comes). Expiry is lazy: an
 *   expired entry is removed when a [take] or [isCurrent] finds it, and every [open] sweeps all expired
 *   entries. No timer runs and the table owns no scope, so between opens an expired entry may still be
 *   held — invisible to [take] and [isCurrent], counted only by [retained].
 * - **Every [open] mints a fresh generation**, unique across the whole table rather than counted per
 *   sender. A host that suspends between taking an entry and acting on it (a policy decision) checks
 *   [isCurrent] afterwards, or finishes with [retire], and discards its result if a later open, a
 *   [drop] or the deadline overtook it. Because generations are never reused, a sender dropped and then
 *   opened again cannot hand a stale decision the number it was waiting on.
 *
 * A [take] answers a challenge once: it hands out the entry and marks it taken, so a second Proof for
 * the same challenge finds nothing. The taken entry stays in the table — still current — so that the
 * decision in flight can tell whether it was superseded, until a later open replaces it, [retire] or
 * [drop] removes it, or its deadline passes.
 *
 * Thread-safe: every operation runs under one lock and none suspends, so a room on a multi-threaded
 * dispatcher may call it from anywhere.
 *
 * @param clock the room's injected clock; deadlines are compared against it and nothing else.
 */
internal class PendingChallenges(private val clock: () -> Instant) {

    /**
     * A challenge handed out by [take]. [generation] identifies this open of [sender]'s entry for
     * [isCurrent]; [keyed] — the Hello, with the key and nonce the gate found in it — and [hostNonce]
     * are what the Proof is checked against. [principal] is who the fabric attested the sender's link
     * as when it said Hello, or null when nothing did: the link the whole exchange is about, which a
     * host compares with the link the id reaches at every step that acts on the exchange.
     *
     * Not a data class: it carries a [ByteArray], whose `equals` is identity.
     */
    internal class Pending(
        val generation: Long,
        val keyed: KeyedHello,
        val hostNonce: ByteArray,
        deadline: Instant,
        val principal: Principal?,
    ) {
        /** When the entry stops being current. [extend] moves it, never after the [take]. */
        @Volatile
        var deadline: Instant = deadline
            internal set
    }

    private class Entry(val pending: Pending) {
        var taken: Boolean = false

        /** The number of the latest Hello this entry stands for: its [Pending.generation], or that of a later copy ([repeats]). */
        var heard: Long = pending.generation

        /** Completed once no proof is waited for any more: it came, or the entry is gone. */
        val settled = CompletableDeferred<Unit>()
    }

    private val lock = reentrantLock()

    // All guarded by [lock].
    private val entries = HashMap<PeerId, Entry>()
    private var nextGeneration = 0L
    private var settled = emptyList<Entry>()

    /**
     * [body] under [lock], and then tells whoever waits for an entry that was settled in there. That may run the waiter right here, on an
     * unconfined dispatcher, so it is not done under the lock. Leave [body] with `return@settling`, never with a plain `return`.
     */
    private inline fun <T> settling(crossinline body: () -> T): T {
        val (result, done) = lock.withLock { body() to settled.also { settled = emptyList() } }
        done.forEach { it.settled.complete(Unit) }
        return result
    }

    /**
     * How many entries the table holds, **including expired ones no sweep or lookup has removed yet**.
     * For tests and diagnostics: it is the one reading that does not expire lazily.
     */
    val retained: Int get() = lock.withLock { entries.size }

    /**
     * Records a challenge sent to [sender] in answer to [keyed], replacing any entry [sender] already
     * had, and first sweeps every expired entry of every sender. The entry stops being takeable or
     * current at [deadline]. [hostNonce] is copied. [principal] is the sender's link's attested
     * principal as the Hello found it, kept on the entry ([Pending.principal]); required, so the
     * caller says what the link was. Returns the new entry's generation, for a caller that must
     * [retire] it without first taking it.
     */
    fun open(sender: PeerId, keyed: KeyedHello, hostNonce: ByteArray, deadline: Instant, principal: Principal?): Long {
        val now = clock()
        return settling {
            // The senders, not the map's entries: on Kotlin/Native an entry is a view into the map, and a removal spoils it.
            entries.filterValues { it.pending.expiredAt(now) }.keys.toList().forEach(::remove)
            val generation = ++nextGeneration
            remove(sender)
            entries[sender] = Entry(Pending(generation, keyed, hostNonce.copyOf(), deadline, principal))
            generation
        }
    }

    /**
     * Whether [keyed], just read from [sender], is a copy of the Hello whose proof the host is deciding on: the same key
     * and joiner nonce, on a link attested as the same [principal]. The caller then leaves the entry alone and sends
     * nothing. [open] would throw away an answer the app's policy may have spent a one-use code on (#4917).
     *
     * `false` while the challenge waits for its proof. That challenge may have gone with a link, so a copy needs another.
     * A copy moves no deadline.
     *
     * It does show that the sender was here just now. A [dropOpenedBy] for a departure read before it leaves the entry
     * standing, as it would one that the copy had opened.
     */
    fun repeats(sender: PeerId, keyed: KeyedHello, principal: Principal?): Boolean {
        val now = clock()
        return settling {
            val entry = liveEntry(sender, now)?.takeIf { it.taken && it.pending.isFor(keyed, principal) } ?: return@settling false
            entry.heard = ++nextGeneration
            true
        }
    }

    private fun Pending.isFor(hello: KeyedHello, principal: Principal?): Boolean =
        keyed.key == hello.key && keyed.joinerNonce.contentEquals(hello.joinerNonce) && this.principal == principal

    /**
     * The challenge pending for [sender], or `null` when there is none, it has expired, or it was
     * already taken. A non-null result marks the entry taken; it stays current (see [isCurrent]).
     *
     * [answering] is the host nonce the Proof says it answers, or null when it does not decode far
     * enough to say; the caller passes what it read either way, so no call site can forget it. A
     * Proof naming another nonce answers an **older** challenge — one a newer Hello from the same
     * sender replaced — and leaves this entry untaken, so the answer to the current challenge still
     * finds it (#3159, Task 1.7). A joiner that says Hello again sends such a proof in good faith,
     * and a refusal would end it; only the sender itself can write under its fabric id, so ignoring
     * the proof hides nothing.
     */
    fun take(sender: PeerId, answering: ByteArray?): Pending? {
        val now = clock()
        return settling {
            val entry = liveEntry(sender, now) ?: return@settling null
            if (entry.taken) return@settling null
            if (answering != null && !answering.contentEquals(entry.pending.hostNonce)) return@settling null
            entry.taken = true
            settled += entry
            entry.pending
        }
    }

    /**
     * Moves the deadline of [sender]'s challenge to [until], if it is still [generation], has not expired and waits for its proof.
     * It never moves back. Once the proof is there, the deadline bounds what the host does with it, and stands.
     */
    fun extend(sender: PeerId, generation: Long, until: Instant) {
        val now = clock()
        settling {
            val entry = liveEntry(sender, now)?.takeIf { it.pending.generation == generation && !it.taken } ?: return@settling
            entry.pending.deadline = maxOf(entry.pending.deadline, until)
        }
    }

    /** Returns once [generation] of [sender] waits for no proof: it was [taken][take], or the entry is gone. */
    suspend fun awaitSettled(sender: PeerId, generation: Long) {
        lock.withLock { entries[sender]?.takeIf { it.pending.generation == generation }?.settled }?.await()
    }

    /** The exchange open with [sender], its proof taken or not, or `null` when there is none. */
    fun openWith(sender: PeerId): Pending? {
        val now = clock()
        return settling { liveEntry(sender, now)?.pending }
    }

    /**
     * Whether [generation] is still [sender]'s live entry: `false` once a later [open] by [sender]
     * replaced it, [drop] removed it, or its deadline passed.
     */
    fun isCurrent(sender: PeerId, generation: Long): Boolean {
        val now = clock()
        return settling { liveEntry(sender, now)?.pending?.generation == generation }
    }

    /**
     * Removes [sender]'s entry, whatever its generation — for a sender that said Goodbye or whose peer
     * was lost.
     *
     * Unconditional is correct there because those events arrive in order on the sender's own link: a
     * Goodbye is handled after every Hello the sender sent before it, so there is no newer entry the
     * drop could wrongly remove. It is **not** correct after a decision that suspended — use [retire] —
     * nor for a departure read from the peer list, which is not ordered against the sender's frames —
     * use [dropOpenedBy].
     */
    fun drop(sender: PeerId) {
        settling { remove(sender) }
    }

    /**
     * The newest number any [open] or [repeats] has given a Hello so far, or `0` before the first. Every
     * Hello read before this call has a number at or below it, and every one read after it one above, so
     * a caller can name "the entries that existed when I looked" without holding the table's lock.
     */
    fun mark(): Long = lock.withLock { nextGeneration }

    /**
     * [mark], then [read], in that order: every entry at or below the returned mark was opened before
     * [read] ran. The order is the point — marked after the read, an entry opened in between would
     * fall below the mark and be dropped as if the read had seen it. [read] runs outside the table's
     * lock, so it may block or take another lock.
     */
    inline fun <T> markBefore(read: () -> T): Pair<Long, T> {
        val mark = mark()
        return mark to read()
    }

    /**
     * Removes [sender]'s entry only if it was opened at or before [mark] (see [mark]), and no copy of its Hello
     * came since ([repeats]); any other is kept.
     *
     * For a drop decided from something read at [mark] time that may be stale by the time the drop
     * runs: the route watcher reads the peer list, finds a sender gone, and acts on it later. A sender
     * that came back and said Hello in between has a newer entry, which belongs to its new link and
     * must survive (#3610).
     */
    fun dropOpenedBy(sender: PeerId, mark: Long) {
        settling {
            val entry = entries[sender] ?: return@settling
            if (entry.heard <= mark) remove(sender)
        }
    }

    /**
     * Removes [sender]'s entry only if it is still [generation] and has not expired, as one step under
     * the table's lock, and returns whether it did.
     *
     * For finishing a decision that suspended between [take] and here, such as a policy call on another
     * coroutine. `isCurrent` followed by [drop] is two separate lock acquisitions: a re-Hello's [open]
     * can land between them, and the drop would then delete the newer generation, so the joiner's next
     * Proof finds nothing and is refused. `false` means the decision is stale — a later open replaced
     * the entry, a drop removed it, or its deadline passed (an expired entry is removed regardless).
     */
    fun retire(sender: PeerId, generation: Long): Boolean {
        val now = clock()
        return settling {
            val entry = liveEntry(sender, now)
            if (entry?.pending?.generation != generation) return@settling false
            remove(sender)
            true
        }
    }

    /** The one way out of the table. Call under [lock]. */
    private fun remove(sender: PeerId) {
        entries.remove(sender)?.let { settled += it }
    }

    /** [sender]'s entry if it has not expired; an expired one is removed. Call under [lock]. */
    private fun liveEntry(sender: PeerId, now: Instant): Entry? {
        val entry = entries[sender] ?: return null
        if (entry.pending.expiredAt(now)) {
            remove(sender)
            return null
        }
        return entry
    }

    private fun Pending.expiredAt(now: Instant): Boolean = now >= deadline
}
