package us.tractat.kuilt.session

import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.session.admit.RejectCode
import kotlin.time.Instant

/**
 * A frame received from an admitted [Member], tagged with their [PeerId].
 *
 * Frames from unadmitted peers are dropped before reaching [Room.incoming].
 */
public data class RoomFrame(
    val sender: PeerId,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RoomFrame) return false
        return sender == other.sender && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = sender.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Events emitted by [Room] describing changes to member membership and liveness.
 *
 * All events that carry timestamps use [kotlin.time.Instant] sourced from the
 * injected clock — never [kotlin.time.Clock.System.now()] directly.
 */
public sealed interface MembershipEvent {
    /**
     * A new peer completed the admit handshake and entered the roster.
     *
     * [returning] is set when the member is a device whose seat was gone and whose pass let it back
     * in without the host's admission policy being asked (#3222): the same device coming back after
     * its hold ran out, inside the time its host gave it. It is a new membership all the same. Null
     * for an ordinary admission, an additional seat, and a takeover under a new id. The host sets it,
     * and every other member reads it from the host's `Welcome`.
     */
    public data class Joined(val member: Member, val returning: ReturningMark? = null) : MembershipEvent

    /**
     * A peer left the room: a clean leave, or a transport disconnect after admission. One naming this
     * room itself with [LeaveReason.Superseded] ends it, and a joiner can end that way before it was
     * ever admitted: a new process reusing a superseded peer id under the same key, refused at its
     * first Hello (Decided 32). It is then the room's only terminal event, in place of
     * [AdmissionFailed].
     *
     * One naming this room itself with [LeaveReason.Error] ends it too: the room could no longer read its
     * seam, because taking a frame threw or the seam's incoming stream failed (#4340). Its message says
     * which error. The room then leaves with the same reason, on either role and at any point in its life.
     */
    public data class Left(val peerId: PeerId, val reason: LeaveReason) : MembershipEvent

    /**
     * A peer's transport link dropped; a reconnect window may be open.
     *
     * **Dual-role.** Emitted on the **host's** events when an admitted joiner goes unresponsive
     * (driven by [us.tractat.kuilt.session.partition.PartitionEvent.PeerUnresponsive], with the
     * member's [Liveness] transitioning to [Liveness.Partitioned]); and on a **joiner's** events
     * when its host link tears and the joiner begins an in-window resume attempt (#1037). Either
     * way [peerId] identifies the peer whose link dropped (the joiner, or the host, respectively).
     *
     * [reason] classifies why the link is down (silent timeout / backpressure / transport close),
     * so a consumer can tailor its "reconnecting…" surface — see [ReconnectReason].
     */
    public data class Partitioned(
        val peerId: PeerId,
        val at: Instant,
        val reason: ReconnectReason,
        /**
         * This peer's own [Room.localFabric] at the instant this event was emitted.
         *
         * **Precedence.** When this is [FabricAvailability.Unavailable], this event is **not
         * evidence about [peerId]** — our own end of the fabric was down, so their silence says
         * nothing about them. Read it off the event rather than correlating two streams by
         * timestamp (#1712).
         *
         * That inference holds where *we* observed the silence — our own detection or our own link
         * tear. It does **not** hold for a host-relayed pause: that report is host-authoritative and
         * arrived over a link working well enough to deliver it, so an `Unavailable` tag there says
         * only that our own end was down when we processed the report, not that the report is
         * unfounded. Either way [Room.roster]'s liveness stays authoritative.
         *
         * [FabricAvailability.Unknown] means the fabric has no path observer, so precedence cannot
         * be determined — treat it as "no information", not as "we were fine". It is the **normal**
         * value on every fabric without a live OS path observer (see
         * `TransportCapability.watchesPath`), so a consumer must handle it as a first-class
         * third answer rather than a gap.
         *
         * **Best-effort on a bonded multi-transport room** (#1778). Over a `CompositeSeam` the
         * rolled-up availability is an eventually-consistent fold of what each transport last
         * announced, so when *every* transport drops within one dispatch window this tag can capture
         * a briefly-stale value. It converges immediately after — but an event is a snapshot, so the
         * captured value does not. A single-transport room has no such fold and no such window.
         * [Room.localFabric] and [Room.roster] are the authoritative surfaces: re-read
         * [Room.localFabric] at handling time if a decision must be certain.
         */
        val localFabric: FabricAvailability,
    ) : MembershipEvent

    /**
     * A partitioned peer's link recovered before the window expired.
     *
     * The member's [Liveness] transitions back to [Liveness.Connected].
     * Driven by [us.tractat.kuilt.session.partition.PartitionEvent.PeerRecovered], or on a member
     * other than the host by the host's announcement that the peer is back. That announcement covers
     * a partitioned peer whose return the host restored, so those members see this event where the
     * host and the returning peer see [Resumed].
     *
     * **Never the answer to a joiner's Hello.** A joiner whose host link tore says Hello again, and
     * the host's answer ends that arc with [Resumed] (its seat came back) or [Readmitted] (the seat
     * was gone and the host admitted it afresh), or the window ends it with [HostLost] — never with
     * `Recovered(host)`, since a returning joiner does not know whether it came back inside the
     * host's window until the host's answer says so (#3615). A heartbeat partition that heals with
     * no tear is different: the joiner says no Hello, nothing answers one, and the arc still ends in
     * `Recovered(host)`.
     */
    public data class Recovered(val peerId: PeerId, val at: Instant) : MembershipEvent

    /**
     * A reconnect window opened for a peer whose link dropped.
     *
     * **Dual-role.** Emitted on the **host's** events when a joiner goes unresponsive and the
     * host opens a window to hold its seat ([peerId] = the joiner; if the joiner returns
     * before [expiresAt], [Resumed] follows, otherwise [Left] with [LeaveReason.PartitionExpired]);
     * and on a **joiner's** events when its host link drops and the joiner opens its own window
     * ([peerId] = the host). Where the link tore, the joiner re-weaves and says Hello again, and the
     * host's answer ends that window one of two ways: [Resumed] when the seat came back, [Readmitted]
     * when the host had let it go and admitted this room afresh — a new membership, though the room
     * stays in session. Otherwise the window ends in [HostLost] (#3615). Where the host merely went
     * quiet and the link heals with no tear, no Hello is said and [Recovered] ends the window.
     * [expiresAt] is the wall-clock instant at which the window closes.
     *
     * **A second one for a member whose window is still open is a new time, not a new outage.** Show the new [expiresAt], and no second
     * message. A new outage begins with [Partitioned]. It comes on both sides in the same way, whenever the deadline moves. On the host that is
     * when it notices the loss again, or when its [JoinerReconnectController][us.tractat.kuilt.session.partition.JoinerReconnectController]
     * gives another deadline than the one announced. On a joiner it is while its link still moves: bytes come from the host at 3 KiB/s or
     * more, or its own Hello has yet to leave the device (#3620). It then comes once for each sixth of
     * [reconnectWindow][us.tractat.kuilt.liveness.HeartbeatConfig.reconnectWindow], and every 5 s if that is 30 s or more.
     *
     * A long return can push everything before it out of what [Room.events] replays. So a late subscriber may see only the newest of
     * these, and [Room.roster] says who is away.
     */
    public data class WindowOpened(val peerId: PeerId, val expiresAt: Instant) : MembershipEvent

    /**
     * A partitioned joiner came back to its own seat.
     *
     * Emitted on the **host's** events when a joiner whose seat the host held `Partitioned` said
     * Hello again, proved the seat's device key, and the reconnect window was still open: once per
     * partition (#3215). A restore of a seat the host still held connected — a retry, or a restart
     * faster than the host noticed — emits nothing, since the host never saw the member go. Also
     * emitted on the **joiner's** events, with its own id, when the host's answer names the
     * membership it already held.
     *
     * On a joiner the host's answer heads an admission burst naming every member the host holds, and
     * the joiner rebuilds its roster from it, as it does after [Readmitted] (#3615): a member that
     * left while its link was down, whose departure went down that link, follows this event as a
     * [Left] with [LeaveReason.Unobserved].
     */
    public data class Resumed(val peerId: PeerId) : MembershipEvent

    /**
     * This room's seat was gone when it came back, and the host admitted it afresh (joiner
     * perspective only; [peerId] is this room's own id).
     *
     * The reconnect that [WindowOpened] began has ended in a **new membership**: the host had let the
     * old seat go — its window expired, or the seat was released to a fresh decision — so it admitted
     * this room as a new member under the same id. The host and every other member see that as
     * `Left(peerId, PartitionExpired)` followed by `Joined(peerId)`. Whatever an app tied to the old
     * membership — a game seat, a turn in progress, a replica's view of what this peer had sent — is
     * not carried over: treat it the way you treat a first admission. Where the old seat came back,
     * the event is [Resumed] instead, and [Recovered] is never the answer to a return.
     *
     * The room keeps the new membership; it is still in session. Its roster is rebuilt from the
     * host's admission burst, which follows this event and which the host's own `Welcome` closes: a
     * member that joined meanwhile arrives as [Joined], and a member that left while this room was
     * away, whose departure it never heard, leaves as [Left] with [LeaveReason.Unobserved]. Read
     * [Room.roster] once those have arrived, not on this event.
     *
     * **Why an event of its own, and not `Left(self)` then `Joined(self)`** (#3615). On a joiner,
     * `Left(self)` already means the room is over ([LeaveReason.Superseded] ends it), and a joiner
     * never lists itself, so it has never emitted `Joined(self)`. Reusing the pair would read as an
     * ending to every handler written for that meaning. A new type costs an exhaustive `when` a
     * compile error instead, which is the point: an app whose state rests on membership continuity
     * is told by its compiler that there is now a case where continuity breaks.
     */
    public data class Readmitted(val peerId: PeerId) : MembershipEvent

    /**
     * The host's transport link was permanently lost (joiner perspective only).
     *
     * Terminal state. [Room.broadcast] and [Room.sendTo] become silent no-ops after this event.
     *
     * Treat it as the last word, even though it may not arrive last. An event racing it on another
     * thread can land just after it, so ignore everything that follows: a [Partitioned] or
     * [WindowOpened] would start a countdown no event ends. Stop any countdown already running too,
     * since no [Recovered] or [Left] will come for it. Neither a [Resumed] nor a [Readmitted] follows
     * it: the host's `Welcome` that arrives once the host is lost closes nothing and emits nothing.
     *
     * The room then ends itself as [Room.leave] does: [Room.roster] empties and every
     * [Room.incomingFrom] flow completes. The event comes first and the room does not wait for a
     * handler, so a handler reading `room.roster.value` may see either the old list or an empty one.
     * Keep what you need from the roster before this event rather than reading it here.
     *
     * Driven by [us.tractat.kuilt.session.partition.PartitionEvent.PeerLost] for the
     * host peer. The room does not auto-elect a new host.
     *
     * [reason] classifies the terminal failure (window expired / refused / unrecoverable) — see
     * [FailureReason], the post-admission analogue of [AdmissionFailure] on [AdmissionFailed].
     */
    public data class HostLost(
        val at: Instant,
        val reason: FailureReason,
        /**
         * This peer's own [Room.localFabric] at the instant this event was emitted.
         *
         * **Precedence.** When this is [FabricAvailability.Unavailable], this event is **not
         * evidence about the host** — our own end of the fabric was down, so its silence says
         * nothing about it. This is the highest-value site for the distinction: a joiner whose own
         * radio died would otherwise render "the host is gone" (#1712). Read it off the event
         * rather than correlating two streams by timestamp.
         *
         * [FabricAvailability.Unknown] means the fabric has no path observer, so precedence cannot
         * be determined — treat it as "no information", not as "we were fine". It is the **normal**
         * value on every fabric without a live OS path observer (see
         * `TransportCapability.watchesPath`), so a consumer must handle it as a first-class
         * third answer rather than a gap.
         *
         * **Best-effort on a bonded multi-transport room** (#1778). Over a `CompositeSeam` the
         * rolled-up availability is an eventually-consistent fold of what each transport last
         * announced, so when *every* transport drops within one dispatch window this tag can capture
         * a briefly-stale value. It converges immediately after — but an event is a snapshot, so the
         * captured value does not. A single-transport room has no such fold and no such window.
         * [Room.localFabric] and [Room.roster] are the authoritative surfaces: re-read
         * [Room.localFabric] at handling time if a decision must be certain.
         */
        val localFabric: FabricAvailability,
    ) : MembershipEvent

    /**
     * **This peer's own end** of the fabric carrying this room can no longer carry frames.
     *
     * Self-attributed and **session-scoped** — it says nothing about the device as a whole. A peer
     * in two rooms over two fabrics gets this independently per room, and neither speaks for the
     * other; a room over a bonded `CompositeSeam` emits it only when every woven ply is down.
     *
     * Emitted only on a transition **into** [us.tractat.kuilt.core.FabricAvailability.Unavailable].
     * A move into [us.tractat.kuilt.core.FabricAvailability.Unknown] emits nothing — "we stopped
     * being able to tell" is not a loss. Read [Room.localFabric] for the authoritative level; this
     * is the notification. [reason] is the transport's own words.
     */
    public data class LocalFabricLost(val at: Instant, val reason: String) : MembershipEvent

    /**
     * This peer's own end of the room's fabric can carry frames again.
     *
     * Emitted on a transition into [us.tractat.kuilt.core.FabricAvailability.Available] when the
     * last decided state was [us.tractat.kuilt.core.FabricAvailability.Unavailable] — including
     * when the path passed through [us.tractat.kuilt.core.FabricAvailability.Unknown] on the way
     * back. Never emitted for a first-ever `Available`: nothing was lost.
     *
     * **A room whose fabric was already `Unavailable` when it was constructed emits this with no
     * preceding [LocalFabricLost].** That is deliberate, not a gap: [Room.localFabric] carried the
     * initial `Unavailable` from the start, so the consumer was never misinformed — there was simply
     * no transition to announce. Consumers must not treat a `Lost` as a precondition for a `Restored`.
     */
    public data class LocalFabricRestored(val at: Instant) : MembershipEvent

    /**
     * The joiner's admit handshake failed terminally — it never entered a roster
     * (joiner perspective only).
     *
     * Terminal state. [Room.broadcast] and [Room.sendTo] become silent no-ops after this event.
     * As with [HostLost], an event racing it on another thread can land just after it: ignore
     * everything that follows.
     *
     * Distinct from [HostLost]: [HostLost] means an *already-admitted* joiner lost its host;
     * [AdmissionFailed] means admission never completed at all. Emitting it is the loud
     * alternative to the pre-#1178 silent hang — without it, a dropped or refused `Hello`
     * left the consumer waiting on [Room.roster] forever with no signal.
     *
     * [reason] separates an active host refusal from silence — see [AdmissionFailure].
     *
     * A refusal and silence are two of the four ways a never-admitted joiner ends. The other two are not
     * this event, and a room ends one way only. A joiner refused because its peer id was superseded
     * under its own key ends `Left(self, LeaveReason.Superseded(by))` instead ([Left]). One that can no
     * longer read its seam ends `Left(self, LeaveReason.Error(…))` (#4340), and that is terminal too.
     */
    public data class AdmissionFailed(val reason: AdmissionFailure, val at: Instant) : MembershipEvent
}

/**
 * Why a joiner's admit handshake failed terminally. See [MembershipEvent.AdmissionFailed].
 */
public sealed interface AdmissionFailure {
    /**
     * The host actively refused admission with an [us.tractat.kuilt.session.admit.AdmitMessage.Reject]
     * — for example the #1172 room-mismatch gate, which arrives as
     * [us.tractat.kuilt.session.admit.RejectCode.RoomMismatch]. [message] is the host's stated
     * reason (for logs); [code] is its structured counterpart, and is what to branch on. A host
     * that predates typed codes surfaces [us.tractat.kuilt.session.admit.RejectCode.Unknown].
     * Retrying the same request is futile; the joiner needs to change something (e.g. its target room).
     */
    public data class Rejected(
        val message: String,
        val code: RejectCode = RejectCode.Unspecified,
    ) : AdmissionFailure

    /**
     * No [us.tractat.kuilt.session.admit.AdmitMessage.Welcome] arrived within the admit deadline —
     * the host may be absent, or the joiner's `Hello` was dropped. Unlike [Rejected] this is silence,
     * not a refusal, so a later retry may succeed. It may also be the joiner's own refusal: a joiner
     * whose tag names a room refuses a host that declares none (#4086), and retrying that host
     * changes nothing.
     *
     * It can come only after 5 minutes instead of after the deadline, while much else arrives over the same link (#3620). An app that shows
     * a spinner until then should let its user cancel.
     */
    public data object TimedOut : AdmissionFailure
}

/**
 * A [MembershipEvent.Joined] member is a device coming back on the pass its host gave it (#3222):
 * its seat was gone, and the host let it in again without asking its admission policy.
 *
 * [previousId] is the peer id the device last held a seat under in this room, when the host still
 * remembers it; it may equal the member's id now. Null when the host does not: it restarted since,
 * or the last pass it gave that membership has run out. Read it as a hint for carrying what an app
 * knew about that peer over to this one, not as proof of anything: one device may hold several
 * seats, and the device's key, [Member.key], is what names it.
 */
public data class ReturningMark(val previousId: PeerId?)
