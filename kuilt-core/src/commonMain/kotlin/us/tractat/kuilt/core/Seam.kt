package us.tractat.kuilt.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.internal.MappedStateFlow
import kotlin.time.Duration

/**
 * One peer's view of a multi-peer session.
 *
 * Symmetry: every peer in the session holds an identical Seam — there
 * is no client/server distinction at this layer. A two-peer topology
 * (e.g. the existing WebSocket transport) is just the degenerate case
 * with `peers.value.size == 2`.
 *
 * **Fabric lifecycle:** [state] tracks whether the fabric can carry frames.
 * Wait for [SeamState.Woven] before sending on fabrics that may take time
 * to establish their link (radio/mesh transports). Relay transports reach
 * [SeamState.Woven] essentially immediately.
 *
 * **Send semantics:**
 * - [broadcast] while [SeamState.Weaving] (the fabric is forming, or a recoverable multipath
 *   rollup has no live ply right now — e.g. a composite whose every ply is currently torn), or
 *   [SeamState.Woven] with no other peers: **best-effort** — never throws; delivery is simply not
 *   guaranteed until [SeamState.Woven]. A fully-degraded but recoverable composite [broadcast] is
 *   therefore a best-effort zero-target no-op, not an error. (A tiered union whose *both* tiers are
 *   torn is instead terminal [SeamState.Torn] — its one-shot merged `incoming` cannot recover — so a
 *   send there throws, per the `Torn` rule below.)
 * - [sendTo] when the addressed peer is absent from [peers]: throws
 *   [PeerNotConnected].
 * - [sendTo] addressed to [selfId]: throws [IllegalArgumentException] — a self-send has no meaning
 *   here, and [broadcast] is the loop-back surface. Deliberately **not** [PeerNotConnected]: see
 *   [sendTo].
 * - [sendTo] of a payload over [maxPayloadBytes]: throws [PayloadTooLarge]; [broadcast] instead
 *   drops it (best-effort, as above). An obligation on an implementation that *publishes* a budget
 *   — a seam reporting `null` owes nothing here — and one every in-tree **fabric** seam that
 *   publishes one meets (#2069). A **decorator** passes on the refusal of the seam it wraps, in its own
 *   numbers, so a payload above its number that the addressed link takes is delivered (#2642). See
 *   [maxPayloadBytes].
 *   Note it is the one refusal that does **not** depend on the seam's state — a `Woven` seam
 *   raises it — so a caller catching only [PeerNotConnected] does not cover addressed sends on a
 *   seam that publishes a budget.
 * - Either call when [SeamState.Torn]: throws [SeamTorn]. `Torn` is the only
 *   *state-driven* refusal (it is unconditionally terminal — see [SeamState]); the payload-size
 *   refusal above is orthogonal to state.
 *
 * ## Collecting incoming frames
 *
 * Collect [incoming] exactly once per `Seam`. For multiple consumers, wrap with
 * `shareIn` in a coroutine scope you control.
 *
 * @sample us.tractat.kuilt.core.sampleIncomingFanout
 */
public interface Seam {
    /** This peer's own identifier. */
    public val selfId: PeerId

    /**
     * Live set of peers currently connected. Includes [selfId].
     *
     * **Initial value invariant:** The initial value of this `StateFlow` is `{ selfId }` —
     * this peer is included from the moment a `Seam` is created, even before any remote
     * peers connect. This makes `peers.value.size > 1` a reliable sentinel for "at least
     * one remote peer is connected."
     *
     * Every subsequent emission reflects the current connected peer set, always including
     * this peer's own id. Remote peers are added when connections complete and removed
     * when connections drop.
     *
     * ## Membership, not one-hop reachability
     *
     * A peer here is one this seam can carry a frame to — **not** necessarily over a direct link.
     * A `Seam` may be a *view* whose route is longer than one hop: a room's channel view publishes
     * the admitted roster, and on a star fabric a co-spoke in that roster is reached by relaying
     * through the host (#1994). So do not read this set as "peers I hold a link to". On a star that
     * is a strictly smaller set, and the gap between the two is what #1994 was: a view published the
     * roster here while routing [sendTo] through the transport, so it named peers it could not then
     * address.
     *
     * The obligation the set does carry is that pairing. A peer in `peers` must be addressable by
     * [sendTo] — by whatever hop count the implementation uses — so an implementation that publishes
     * a peer it has no route to is the bug, not the caller that believed it.
     *
     * ## A Torn seam has no reachable peers — collapse this to `{ selfId }`
     *
     * Once the seam reaches [SeamState.Torn] this set **must** be exactly `{ selfId }`. A torn fabric
     * can reach nobody, so a remote peer left here is a claim [sendTo] immediately disproves by
     * throwing [PeerNotConnected] for a peer `peers` calls reachable. Publish the collapsed roster
     * **before, or atomically with, latching `Torn`**, so a consumer woken by the terminal state
     * already observes the collapse. `LinkSeam.tearDown` collapses then tears; `MeshSeam.tearDown`
     * does both inside one lock section — either shape is fine.
     *
     * This is load-bearing, not tidiness. A seam that *folds other seams* —
     * [us.tractat.kuilt.core.composite.CompositeSeam] bonding plies — decides which peers are
     * reachable from each member's `peers`, and its liveness test is only that the member is still
     * attached. A member that latches `Torn` without collapsing therefore keeps contributing peers to
     * that fold until it is detached, leaving the composite advertising a peer reachable only through a
     * dead transport. Before this was stated, what closed that gap was a *convention* every in-tree
     * fabric happened to follow rather than a rule an implementor could read (#1816).
     *
     * Asserted by `SeamConformanceSuite.peersCollapseToSelfIdWhenTorn`, which no fabric can switch off.
     *
     * **What the TCK can and cannot see.** It asserts the terminal *value* — a `Torn` seam's `peers` is
     * `{ selfId }` — and not the *ordering*, because it must work against a fabric whose seams it drives
     * through a dispatcher: a collector that resumes after `close()` returns always reads the settled
     * value, so an ordering assertion there would pass for every implementation and prove nothing. That
     * makes the ordering clause above no less binding, only unenforceable from a portable suite. Pin it
     * per fabric with an *inline* collector, as `CompositeCloseCollapseOrderTest` does — it reads `peers`
     * from inside the `Torn` write itself, and a fabric that latches before collapsing fails it while the
     * TCK obligation stays green.
     */
    public val peers: StateFlow<Set<PeerId>>

    /** The fabric's lifecycle as observed by this peer. */
    public val state: StateFlow<SeamState>

    /**
     * The largest `payload` a single [broadcast] or [sendTo] may carry, or `null` when this seam
     * cannot tell.
     *
     * `null` means **unknown, not unbounded** — it is the honest answer from a fabric with no frame
     * ceiling it can name, and a caller must treat it as "no guidance", never as "any size is
     * fine". A non-null value is a promise: a payload of that size or smaller will not be refused
     * by this seam *for being too big*. (It may still fail for every other reason a send can fail.)
     *
     * **It is the largest frame, and not a good size for a chunk.** Everything behind a frame waits for the whole of it. A frame
     * of 16 MiB takes 80 s at 200 KiB/s, and nothing else gets through in that time. So send a large payload in chunks of 64 KiB, or
     * of this many bytes where that is less.
     *
     * ## Why the contract needs this at all
     *
     * A framed fabric rejects an oversize frame — `:kuilt-stream`'s `framed()` throws
     * `FrameTooLargeException` — and every layer that *wraps* a payload before handing it down
     * spends some of that ceiling on its own header. Without a published limit those two facts meet
     * only at run time, in the failure: a payload that fits when sent directly overflows once a
     * decorator wraps it, and the caller learns the difference from a fabric-level error it had no
     * way to anticipate (#2047). Publishing the number lets a wrapper subtract its own cost and
     * hand the caller a bound it can actually respect.
     *
     * ## What a decorator owes
     *
     * A [Seam] that decorates another and adds bytes reports the delegate's limit **less its own
     * overhead**, floored at zero — the idiom `inner.maxPayloadBytes?.let { (it - cost).coerceAtLeast(0) }`.
     * Subtract **unconditionally**, even when the overhead is only paid on some routes: a limit
     * that moves with routing is a TOCTOU trap, because the route can change between the caller's
     * check and its send. A stable, conservative bound is the only useful one.
     *
     * A decorator that adds no bytes delegates unchanged. Leaving the default in place is safe but
     * lossy — it discards a bound the fabric underneath does know.
     *
     * An implementation that publishes a limit should refuse an over-budget payload with
     * [PayloadTooLarge] rather than letting a fabric-level error out, subject to each method's own
     * contract: [sendTo] is addressed and reports, [broadcast] is best-effort and drops.
     *
     * **A decorator does not check its own number. It passes the refusal from below on, in its caller's
     * terms**, with [PayloadTooLarge.lessFraming] (#2642). The published number is the least that any route
     * carries, so checking it here would refuse a payload that the addressed peer's link takes. So a
     * payload over [maxPayloadBytes] may still be carried. If it is refused, the refusal names what this
     * send would have accepted, which is never less than the published number.
     *
     * ## Publishing IS enforcing, and the check is per link (#2069)
     *
     * The in-tree fabric seams pre-check every send. They check the **connection's**
     * [us.tractat.kuilt.core.fabric.LinkTraits.sends], not this value: a link's ceiling is
     * fixed for the life of the link, whereas this aggregate moves, so checking here would leave a
     * check-then-send window a tightening could slip through — and on a mesh it would refuse a
     * payload the addressed link could carry.
     *
     * What that replaced is worth stating, because it is the failure mode a *published-but-unchecked*
     * budget produces anywhere: `LinkSeam.sendTo` enqueued and returned *success*, and its write loop
     * — which cannot tell an oversize frame from a dead wire — then tore the whole seam down
     * asynchronously, after the caller had been told the send was accepted; `MeshSeam.sendTo` routed
     * the same failure into its removal, evicting a healthy recipient as though its link had died.
     * Publishing a number nothing checks is worse than publishing none.
     *
     * The TCK now holds every fabric that publishes a number to it at both edges.
     *
     * `NwSeam` is where the distinction was drawn, and it is worth keeping. It enforced a 16 MiB
     * ceiling and refused above it while publishing nothing — deliberately, because publishing is a
     * *promise to carry*, not merely to refuse, and its receive path dropped bytes under a
     * multi-chunk burst, so a frame that size never completed. **A fabric may enforce a bound it
     * cannot yet promise; those are different claims, and only the second one this value makes.**
     * The withholding ended with #2134, which gave the receive path real backpressure — so `NwSeam`
     * now publishes its ceiling, and the TCK's `payloadOfExactlyTheBudgetIsCarried` (the case that
     * found the defect) is what holds it to it.
     *
     * ## A reading, not a lease
     *
     * This value may move. A mesh reports the minimum across its live links, so a peer attaching
     * over a tighter transport lowers it. Read it per send; a caller that reads once and trusts the
     * value for a whole batch can be refused part-way through, correctly.
     */
    public val maxPayloadBytes: Int? get() = null

    /**
     * Per-ply lifecycle breakdown. Single-ply fabrics report a one-entry map
     * keyed by [PlyId.Sole]. Invariant: `state.value` equals the rollup of
     * `plies.value.values` under "any ply Woven ⇒ Woven".
     */
    public val plies: StateFlow<Map<PlyId, SeamState>>
        get() = MappedStateFlow(state) { mapOf(PlyId.Sole to it) }

    /**
     * What the fabric carrying this session is, whether it is usable right now, and what it
     * promises. Updates as links, radios, permissions and network paths change.
     *
     * A fabric that watches its path keeps this current, and says so in [TransportCapability.watchesPath].
     * One that does not watch it says [FabricAvailability.Unknown], and never a confident `Available`.
     *
     * A seam over another seam gives the answer of the one it wraps, through [mapCapability] if it
     * changes any of it. `Seam by inner` already does.
     */
    public val capability: StateFlow<TransportCapability>

    /**
     * Frames received from peers, each peer's in send order, delivered to **a single collector**.
     * Cold/single-collection semantics: collect once per [Seam]; fan-out consumers
     * wrap with `shareIn`. A second concurrent collector is unsupported and will race.
     *
     * **One exception to the order: two peers that dial each other at one moment,** on a fabric where both can dial. Two links open, and one of
     * them is closed. If that one opens here more than 2 s after the other, what the peer had written on it comes late: after frames that it sent
     * later, as one run in its own order. Nothing is lost or repeated. Up to 2 s, the frames of the first wait for the second, so mostly nobody
     * notices. If your protocol cannot bear even that, number the frames, or send the second when the first has been answered (#4855).
     *
     * **Termination contract:** this flow **completes** (the collection terminates normally)
     * once the seam reaches [SeamState.Torn] — whether via a local [close] call or a
     * remote disconnect. Consumers that own resources tied to the incoming stream (e.g.
     * [us.tractat.kuilt.quilter.Quilter]) use `.onCompletion { }` to
     * self-clean when the seam tears, without requiring the caller to call their own
     * `close()` explicitly. Every [Loom] implementation must honour this contract.
     */
    public val incoming: Flow<Swatch>

    /**
     * Send to all other peers. Suspends until accepted by the local transport.
     *
     * A payload over [maxPayloadBytes] is **dropped**, not reported — this call is best-effort, and
     * its most common caller is a timer-driven replication loop that a throw would kill. Read the
     * budget and size to it; [sendTo] is the call that tells you.
     *
     * A send failure must **not** be reported as a cancellation — see [sendTo].
     */
    public suspend fun broadcast(payload: ByteArray)

    /**
     * Send to one peer — never to yourself. Suspends until accepted by the local transport.
     *
     * ## A self-send is REFUSED, and not as PeerNotConnected
     *
     * `sendTo(selfId, …)` throws [IllegalArgumentException] (`require(peer != selfId)`). Addressing
     * yourself has no meaning at this layer: this call names *another* peer to route a frame to, and
     * [broadcast] is already the loop-back surface for a consumer that wants its own frame back.
     *
     * The exception type is the substance of the rule, not a detail. [PeerNotConnected] means
     * "absent from [peers]" — and [selfId] is **in** [peers], always, by that property's initial-value
     * invariant. Reporting it would state something false about the roster, and a caller that
     * (reasonably) reads it as "that peer has gone" would retry, reconnect, or drop the peer over what
     * is really a programming error in its own addressing. An `IllegalArgumentException` says the one
     * true thing: the *argument* was wrong.
     *
     * **Ordering: the [SeamState.Torn] check comes first**, everywhere. State is the coarser
     * precondition — a torn seam cannot carry a frame to anyone, so which peer was named is moot —
     * and it keeps this refusal orthogonal to lifecycle: `sendTo(selfId)` on a live seam is an
     * [IllegalArgumentException], on a torn one a [SeamTorn], on every fabric.
     *
     * Held by `SeamConformanceSuite.sendToSelfIsRefused` for every fabric, on both
     * ends of a role-split pair. It is ungated deliberately (#2428): the check reads two ids the seam
     * already holds and never touches the wire, so no transport can be unable to honour it, and a
     * capability flag would be an opt-out from a universal contract — which is exactly how the
     * behaviour drifted in the first place, unspecified and untested, between fabrics that refused
     * and fabrics that delivered the frame to the other peer instead.
     *
     * ## A send failure must NOT be reported as a cancellation
     *
     * Throw an ordinary exception when the frame cannot be handed to the transport. An implementation
     * must **not** let a `CancellationException` out of this method (or out of [broadcast]) unless it
     * is signalling the *caller's* own cancellation, because the caller cannot tell the two apart: the
     * idiomatic guard ([runCatchingCancellable]) rethrows any `CancellationException`, and a rethrown
     * one **cancels** the calling coroutine rather than failing it — no failure handler runs, and there
     * is not even a stack trace to find it by.
     *
     * The trap is `withTimeout(sendTimeout) { … }`. `withTimeout` throws `TimeoutCancellationException`
     * — which *is* a `CancellationException` — **to its caller**, without cancelling that caller's job.
     * Use `withTimeoutOrNull` and throw a plain `Exception` when it answers `null`. Do not catch the type
     * instead: a caller's own shorter `withTimeout` arrives as the same type (#4393).
     *
     * This is the same obligation [Loom.weave] carries, for the same reason, and it is stated on both
     * because a contract only one method carries is what let a real bug through: a long-lived consumer
     * loop that sends per recipient is cancelled — not failed — by one such throw, so it stops sending
     * for the rest of the session in complete silence. A caller that cannot afford to trust this
     * should guard with `try`/`catch` plus `currentCoroutineContext().ensureActive()` rather than
     * [runCatchingCancellable]; `CompositeSeam.reconcile` and `SeamRoom`'s admit fan-out writer are the
     * in-tree patterns.
     *
     * @throws IllegalArgumentException if [peer] is [selfId] — see the first section. Checked after
     *   the [SeamState.Torn] state check and before the roster lookup, so it is never masked by a
     *   [PeerNotConnected] for an id [peers] names.
     * @throws PeerNotConnected if [peer] is absent from [peers], or was let go while the frame was still
     *   waiting for it. In the second case the peer may have had the frame (#4519). Reserved for a statement about the
     *   **addressee** — never about this seam. A [SeamState.Torn] seam owes its caller a
     *   [SeamTorn], which is *not* a [PeerNotConnected] (#2448): the tear is a fact about
     *   this seam, and reporting it as an absent peer sends the caller re-resolving the roster and
     *   retrying against a fabric that can no longer carry anything. So the [SeamState.Torn] check
     *   comes ahead of the roster lookup, and `SeamConformanceSuite.sendOnTornSeamThrows` holds every
     *   fabric to the distinction. (Placing it ahead of the
     *   self-send guard too is the in-tree convention, but no suite property pins that ordering: the
     *   torn case is only ever exercised with a *remote* addressee, and the self-send obligation
     *   asserts a `Woven` precondition precisely because a torn seam's refusal would satisfy nothing
     *   it asks.)
     * @throws SeamTorn once this seam is [SeamState.Torn], or if a seam underneath it refused the frame because it is
     *   torn. [state] may still be live in the second case.
     * @throws PayloadTooLarge if [payload] exceeds [maxPayloadBytes] — the obligation on a seam
     *   that publishes a budget, and what a caller must be ready for. Independent of [state] (a
     *   `Woven` seam raises it), so a `catch (PeerNotConnected)` written against the state-driven
     *   refusals alone does not cover it. Raised *before* the frame reaches the fabric, so a caller
     *   that gets it knows nothing was written — see [maxPayloadBytes].
     */
    public suspend fun sendTo(
        peer: PeerId,
        payload: ByteArray,
    )

    /**
     * Disconnect from the session. Idempotent.
     *
     * ## A close failure must NOT be reported as a cancellation
     *
     * The obligation [sendTo] states, verbatim and for the same reason: throw an ordinary exception
     * when teardown fails, and never let a `CancellationException` out of this method unless it is
     * signalling the *caller's* own cancellation. The trap is identical — `withTimeout(closeTimeout) { … }`
     * throws `TimeoutCancellationException`, which *is* a `CancellationException`, **to its caller**
     * without cancelling that caller's job. Bound teardown with `withTimeoutOrNull` plus an explicit
     * throw of a plain `Exception` instead.
     *
     * `close` carries it because best-effort cleanup is where the masquerade does the most damage. A
     * library tearing down N things loops over them under a guard; one callee-minted cancellation
     * **cancels that loop** rather than failing one item, so every remaining close is skipped — the
     * leak the cleanup existed to prevent, with no failure handler and no stack trace. The caller
     * cannot simply defend its way out: [runCatchingCancellable] rethrows every
     * `CancellationException` **by type**, and type is exactly what cannot separate "my job was
     * cancelled" from "the callee minted one". (That is why using it inside a
     * `withContext(NonCancellable)` shield is forbidden repo-wide by the
     * `forbidRunCatchingCancellableUnderNonCancellable` build guard: inside the shield our job is
     * never cancelled, so every `CancellationException` reachable there is necessarily callee-minted.)
     * Stating the obligation converts "every caller must defend" into "an implementation that does
     * this is non-conforming" (#1826).
     *
     * ## Every consumer-implemented suspend surface carries this
     *
     * Exhaustively, the surfaces a kuilt call site invokes under a best-effort guard are:
     * [Loom.weave], [broadcast], [sendTo], [flush], this method, and
     * [us.tractat.kuilt.core.fabric.Connection.send]/[us.tractat.kuilt.core.fabric.Flush.Confirms]/
     * [us.tractat.kuilt.core.fabric.Connection.close]; outside `:kuilt-core`, `Room.leave` and
     * `Room.flush`. Each points here or at [sendTo] rather than restating it.
     *
     * Asserted by `SeamConformanceSuite.closeDoesNotReportFailureAsCancellation`.
     *
     * ## Frames still queued are not this method's problem
     *
     * Closing does not wait for anything to drain, and it must not: a close is also how a caller gets
     * out from under a writer stuck on a peer that has stopped reading. A send that returned has only
     * been accepted, so a close straight after it can lose the frame. To wait first, call [flush].
     *
     * ## Do not wait here for the room above to leave
     *
     * `Room.leave` calls this method and returns only when it has. An implementation that calls back into
     * `Room.leave` on the coroutine it was called on is let through. One that hops to another coroutine,
     * calls it there and waits for the answer waits for itself, and neither call ever returns (#3043).
     */
    public suspend fun close(reason: CloseReason = CloseReason.Normal)

    /**
     * Wait, up to [timeout], until a [close] from this end cannot throw away any send this seam accepted
     * before this call.
     *
     * The call for "send, then close": without it a frame still queued on this device is lost to the
     * close, and a `delay` only guesses at how long the queue takes.
     *
     * **Some seams answer [FlushOutcome.Unsupported] today**, `RoomHubSeam` and `NwSeam` among
     * them. `NwSeam` first waits until its transport has taken what it had queued. On all of them, deleting a working `delay` just loses the frame sooner, so keep it or
     * an acknowledgement until your fabric answers. What confirms a drain, a list that only grows:
     * a `LinkSeam` or a mesh over WebSockets, TCP or WebRTC, and `InMemoryLoom`. Some of those transports cannot tell, such as WebRTC's, and
     * then the far end's kuilt has to have read the frames ([FlushOutcome.Drained]). In a link of two it may be one that does not report. Then the answer is
     * [FlushOutcome.Unsupported] too.
     * A mesh waits for every peer, and one that leaves meanwhile does not count. A seam over other seams, such as `CompositeSeam` or a mux channel, waits for all of them
     * and gives the least certain answer.
     *
     * @sample us.tractat.kuilt.core.flushThenCloseSample
     *
     * ## Which sends it covers
     *
     * It is a **barrier, not a wait for quiet.** It covers every [sendTo] and [broadcast] that returned
     * before this call began, and it may cover one still suspended in backpressure at that moment. A
     * send that starts after this call is not waited for, so a busy sender cannot starve a flush
     * however long it keeps sending, and a flush that returns says nothing about the queue being empty.
     *
     * ## What each outcome means
     *
     * - [FlushOutcome.Drained]: a [close] after this goes out behind those frames, so it cannot be what
     *   throws them away here. **Never a statement about the remote peer**, and it has limits worth
     *   reading: [FlushOutcome.Drained] lists them.
     * - [FlushOutcome.Unsupported]: this seam cannot tell. The answer to give, rather than claim a drain that
     *   nobody looked for. Say in a comment why it cannot.
     * - [FlushOutcome.TimedOut]: not confirmed in time. A stalled writer ends up here: the seam stays up,
     *   no frame is dropped, the writer stays where it is, and the next flush starts a new wait. Calling
     *   [close] is what unsticks the writer.
     * - [FlushOutcome.Failed]: the seam tore before the barrier was confirmed, or was already
     *   [SeamState.Torn]. A [close] from another coroutine ends a pending flush this way.
     *
     * ## What an implementation owes
     *
     * An implementation that holds no queue of its own and hands a frame over before `sendTo` returns
     * reports [FlushOutcome.Drained] straight away, or [FlushOutcome.Failed] once torn. One with a queue
     * orders a barrier through it, then asks whatever it wrote to: `LinkSeam` is the pattern, and
     * [flushWithin] is the timeout-and-cancellation half of it.
     *
     * **There is no default, because a decorator that forgot to pass the call on lost frames.** It answered at once,
     * so the caller closed while the seam below still held the last ones (#4368).
     *
     * A decorator adding **no queue of its own** delegates; class delegation (`Seam by inner`) already
     * does. A decorator that **does** queue must not rely on that, because the delegate's answer says
     * nothing about frames still waiting above it. Drain your own queue first, then ask the delegate,
     * and report [FlushOutcome.Unsupported] if the delegate does. A decorator that cannot tell answers
     * that too, rather than guessing, and under class delegation it has to override to say so: reporting
     * [FlushOutcome.Drained] for a queue nobody checked is the failure this contract exists to prevent.
     *
     * The answer is a value. Implementations must not throw for a failure or a timeout, and the only
     * `CancellationException` allowed out is the caller's own — the obligation on [close], and
     * [flushWithin] discharges it.
     *
     * @param timeout how long to wait. [kotlin.time.Duration.INFINITE] waits as long as it takes, so it
     *   ends only when the barrier is reached, the seam tears, or the caller is cancelled. **That can take as long as the slowest app at
     *   a far end needs to make room,** which may be minutes: a link that waits for reports ([FlushOutcome.Drained]) is kept while that app reads on. So name a
     *   limit if a [close] is to follow. Zero or less does not wait.
     */
    public suspend fun flush(timeout: Duration): FlushOutcome

    /**
     * How many bytes have come straight from [peer] so far, or `null` if this seam cannot tell.
     *
     * **It is a sign of life while a large frame is on its way.** Nothing else gets through meanwhile, no ping and no pong, and
     * over a slow link that can take minutes. The bytes of that frame show that the peer is there. `HeartbeatPartitionDetector` in
     * `:kuilt-liveness` looks at this once an interval, and takes growth as a sign (#3620).
     *
     * ## What a number promises
     *
     * - **The bytes of an unfinished frame are in it.** A seam that can count whole frames only answers `null`: the reader of
     *   [incoming] knows those already.
     * - **Only what the peer's own seam sent is in it.** What a link says for itself, such as that it has taken a frame, is not. It
     *   would go on after the app at the far end has stopped.
     * - **It does not go down while the peer stays in [peers]** on one session. When a link replaces another, it goes on from there.
     *   Once the peer has left, or the seam has moved to another connection, it may start again from zero. So a lower number means
     *   a new start. It never means silence.
     * - **Only a peer with a direct link has one.** Frames that another peer passed on count for the peer that passed them on.
     *
     * **A link that counts this way also has to notice by itself that it is dead,** and let its far end go once that end stops taking what
     * is sent to it. A room that waits for an answer lets its time stand still while the question is queued on this device. On a dead
     * link that says nothing, one queued Hello can then take the whole 10 minutes of a return, where a new link might have worked.
     *
     * `null` for [selfId], for a peer that is not in [peers], and on every seam that cannot count this way. Compare two
     * readings, and read nothing else into the size: it counts whatever shares the link, framing included.
     *
     * ## What a decorator owes
     *
     * The answer of the seam below, under that seam's id for the peer. **There is no default, because a decorator that forgot to
     * pass it on would look like a fabric that cannot tell.** Class delegation (`Seam by inner`) passes it on.
     *
     * It does not suspend, and may be called from any thread.
     */
    public fun arrivedFrom(peer: PeerId): Long?
}
