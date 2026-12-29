# Session

A session is what keeps a group of people together in one virtual room even when someone's
phone drops its signal, a laptop is closed mid-game, or a connection just goes quiet for a
few seconds. This is where to look for getting a dropped player back into their seat, telling
who is still actually around versus who is really gone, and deciding — without any server
picking favourites — which device is in charge when a room full of devices first come together.

## Rejoin & reconnect

**Intent:** a per-game / per-session id both peers agree on — to scope a log or name a table.
**Primitive:** `Room.roomId` (`us.tractat.kuilt.session`). Agreed in the admit handshake at zero extra traffic — don't mint your own and replicate it over a side channel, and don't use the host's peer id, which repeats across every room that host runs. It names the session, not a device: to name a *device* across rooms and launches, use `Member.key` ([below](#device-identity--return)), never `selfId`, which can change on every relaunch. And keep no `(session, device) → seat` record of your own: the seat is the host's, keyed by the device key, as the rejoin entry below says.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#perSessionIdSample -->
```kotlin
public suspend fun perSessionIdSample(room: Room) {
    // Null means "this joiner is not admitted yet", not "this room has no id" — so wait for the
    // value rather than sampling it. A host is non-null immediately and this returns at once.
    val id: RoomId = room.roomId.filterNotNull().first()
    // Both peers read the same value, and a fresh room means a fresh id, so it scopes this game's
    // log or names its table. Pair it with no peer id: selfId names this process, not the device.
    println("log scope: ${id.value}")
}
```

**Intent:** the room's identity is decided *outside* kuilt — a lobby code, an invite link, a matchmaker-assigned game id — and every member must read back that exact value.
**Primitive:** `RoomFactory.host(pattern, roomId = …, admission = …)`. Note what this is **not**: supplying an id does not make a *host restart* resumable. A joiner's room is pinned to its host's device key and room id. A host that restarts with a new id, or a new key, is not that host, so the joiner's reconnect runs out its window and the room ends in `HostLost`: join again with a fresh `Room`. Back with the same key and the same id, the host still has no roster and no reconnect-window registry, so the device is admitted as a new member (`Readmitted`).

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#callerSuppliedRoomIdSample -->
```kotlin
public suspend fun callerSuppliedRoomIdSample(
    factory: RoomFactory,
    pattern: Pattern,
    lobbyCode: String,
    admission: HostAdmission,
): RoomId {
    val room = factory.host(pattern, roomId = RoomId(lobbyCode), admission = admission)
    // Read back off the room, not off the variable you passed in: the room is the thing joiners
    // agree with, and on a joiner this same property is how you learn the value at all.
    return room.roomId.value ?: error("a host room knows its id at construction")
}
```

**Intent:** rejoin / reconnect after a dropped connection; "hold the slot open" for a grace window; get a phone the system killed back into its seat when the user reopens the app.
**Primitive:** none to call — keep the `Room`, and give the factory this device's `DeviceKeyStore`. A joiner built by `SeamRoomFactory` says Hello again after a tear, and the device key its `Hello` proves restores the held seat, unless the device was revoked since it was admitted. Then only a Hello under the seat's own peer id releases it: on a pass issued at or after the revocation the device comes back at once, unvetted, and otherwise it goes to the host's `AdmissionPolicy` as a newcomer and the seat is let go only if the policy admits it. An app relaunched after a kill normally says Hello under a new peer id, since a peer id belongs to one process, so a lost phone found and reopened never gets its revoked seat back: it comes in on a later pass or as a newcomer, and the old seat ends when its hold does, whatever the policy says ([Device identity & return](#device-identity--return)). There is no token and no `resume` call. (`SeamRoom` is `internal`; `SeamRoomFactory` builds it.) Don't re-track the grace window yourself, and don't keep a `(room, device) → seat` record: the host keeps it, keyed by the device key.

| Away for… | What happens | What the host and the other members see |
|---|---|---|
| less than the host holds the seat (`HeartbeatConfig.reconnectWindow`, 60 s by default, counted from when the host noticed the drop) | the same membership comes back, whether the link healed or the app was killed and reopened | under the same peer id, `Resumed` if the host had noticed the drop, otherwise nothing at all; under a new id while the old seat is partitioned, `Left(old, LeaveReason.Superseded(by = new))` then `Joined(new)`; while the old seat is still connected, a second seat, the old one leaving later |
| longer, but inside the pass its host gave it (`GrantTerms.readmitFor`, an hour by default with `AdmissionPolicy.open()`: a device away up to `readmitFor` after its last contact always gets back in, and up to one and a half times it, depending on when it dropped: 60 to 90 minutes with `open()`, whose pass lasts 90 minutes and is renewed every 30 while the device stays connected. A renewal that fails to sign or to send is tried again, more often as the device's pass nears its end, and one the link took and then lost costs nothing: the host lets the device back in on the last pass it signed it, until a host restart or 256 later departures make it forget) | admitted afresh without the host's `AdmissionPolicy` being asked, and the room stays in session; it says `Readmitted` for itself and rebuilds its roster | `Left(old, PartitionExpired)` earlier, then `Joined(new, ReturningMark(previousId))`, naming the id the device last held while the host remembers it |
| longer than the pass | the same, except that the policy decides it as a newcomer | `Left(old, PartitionExpired)` earlier, then `Joined` with no mark |
| any time at all, when the host is a `KtorRoomHost`, which builds a fresh room, with a fresh `roomId`, for each connection | a new room, so the seat the old room holds never comes back. The device is let in unvetted only on a `GrantReach.AnyRoomOfIssuer` pass, which every room of the host trusts; a `ThisRoom` pass names the old room's id, so the policy decides it as a newcomer. A renewal the old link lost is not honoured | the new room's `Joined(new, ReturningMark(null))` on a pass, or `Joined` with no mark; the old room's seat ends when its hold does |

The app makes no call between the drop and the return. The return rows of `RoomConformanceSuite`
check that every room comes back by itself, through its own reconnect, inside a bounded wait. After
an app kill, the launch's ordinary `join` over the same store is the whole of it:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#returnIsAutomaticSample -->
```kotlin
public suspend fun returnIsAutomaticSample(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    deviceId: () -> String,
    tag: Tag,
): Room {
    // One store per device, opened once at launch and shared by every room: it IS the device. In an
    // app that is DeviceKeyStore.platform(…); a fresh InMemoryDeviceKeyStore() every launch makes a
    // new device every launch, and nothing comes back. Beside it, the app's own id for the device,
    // read at every join, so a join after the app minted a new id sends the new one.
    val factory = SeamRoomFactory(loom = loom, scope = scope, clock = clock, deviceKeyStore = keyStore, actAs = { ActAs.Device }, deviceId = deviceId)
    // The first join and the join after an app kill are the same call. A torn link needs none: keep
    // the room, and on a loom that heals its seam in place it says Hello again by itself.
    return factory.join(tag, memberName = "Ada")
}
```

Remembering *which* room to rejoin after a kill is the app's: kuilt keeps the key, not the `Tag`.

Keep the existing room. After a transport tear, a joiner built by `SeamRoomFactory` says Hello
again automatically within the reconnect window. This requires a loom that heals the **same seam
instance** the room already holds, with the **same `selfId`**. `MuxClientLoom` and `NwLoom` provide
that stable handle. The host keys the held seat by peer id and device key, so another device's key
cannot take it over. If the seat was already gone, the Hello is admitted afresh and the room stays in
session, as a new membership: it hears `Readmitted` rather than `Resumed`, and rebuilds its roster
from the host's answer, so a peer who left while it was away leaves its roster too, with
`LeaveReason.Unobserved`. A restore rebuilds the same way.

**Leaving on purpose and joining again is a new room, not a resume** (#3046). Over one `MuxClientLoom`, such as
a lobby and its tables on one link, `leave()` closes the room's channel and the next `join` of that name
opens a fresh one. The host lists the device as a new member. Wait for `leave()` to return before you
join: it says goodbye before it closes the channel, and a join made in between can be handed the channel
that is about to close. Any `leave()` that returns will do, since a second call waits for the first. One
that throws a cancellation may not: the first call ends the room before it throws, but a second one cancelled
while it waits throws at once, with the room still ending. To rejoin after a cancelled `leave()`, call it
again and wait for that.
On a link that stays up, as the lobby's does here, there is no need to wait for the host: it reads the
goodbye first. A persona's link closes with its last room, so with no other room open its next join dials
a new link, and nothing orders the old goodbye before the new `Hello`. A goodbye read late removes the new
member, so there wait until the host has seen the device leave, or keep another room open across the rejoin.

A loom that returns a new seam on each join leaves the old room's seam torn: reconnect ends in
`HostLost`. Rebuilding the room needs no token. Its `Hello` proves the device key the held seat was admitted
under, and a host still holding that seat under the same peer id restores it. A rebuilt room under a
new peer id takes the old seat over while its member is partitioned: every member present sees
`Left(old, LeaveReason.Superseded(by = new))` then `Joined(new)`, and the new member keeps the old one's
identity. A member that was away hears `Joined(new)` on its return and drops `old` as `Unobserved`. Beside a connected seat, such as a second browser tab, it gets a seat of its own, so one key
may hold several seats.

**A peer id belongs to one process, so never reuse a superseded one under the same key.** While the
new id holds the seat, the host refuses every Hello from the old id under that key as superseded,
at once and without an admission timeout. The process that held the old seat ends with
`Left(self, LeaveReason.Superseded(by = new))`. A new process reusing its id never held that seat, so its
join ends in `AdmissionFailed`, with `RejectCode.Superseded`. Once the new id's seat is gone, the old id is admitted like any
other. Nothing expires on a timer.

**A room that can no longer read its seam ends with `Left(self, LeaveReason.Error(…))`** (#4340). Taking a
frame threw, or the seam's incoming stream failed, so nothing more would arrive. Treat it as terminal, as
you treat `HostLost`, `AdmissionFailed` and `Left(self, Superseded)`: it can come on either role, before
admission too, and the room has already left.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#watchTheReturnSample -->
```kotlin
public suspend fun watchTheReturnSample(room: Room) {
    room.events.collect { event ->
        when (event) {
            // The link to the host dropped: the room is saying Hello again until the window closes.
            is MembershipEvent.Partitioned -> Unit
            // This room's own seat came back; state resync follows.
            is MembershipEvent.Resumed -> Unit
            // The seat was gone, so the host admitted this room afresh: still in session, but a new
            // membership. Drop what was tied to the old seat. The roster rebuilds as Joined/Left.
            is MembershipEvent.Readmitted -> Unit
            // The host went quiet and came back with no tear: no Hello was needed, the seat is as it was.
            is MembershipEvent.Recovered -> Unit
            // The window closed, or the host refused the Hello. WHY is in the reason's code.
            // See classifyRejectCodeSample.
            is MembershipEvent.HostLost -> Unit
            else -> Unit
        }
    }
}
```

On the host, and on every other member, the same return reads as one of three shapes. Tell a
member who came back from a stranger by them, never by a display name:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#whoCameBackSample -->
```kotlin
public suspend fun whoCameBackSample(room: Room) {
    room.events.collect { event ->
        when (event) {
            // The same seat under the same peer id: nothing on anyone's screen needs to change.
            is MembershipEvent.Resumed -> Unit
            is MembershipEvent.Left -> when (event.reason) {
                // The same device under a new peer id, which joins next. Move whatever you keyed on
                // event.peerId over to the reason's `by`: that Joined is not a stranger. On this
                // room's own id it means another process of this device took the seat: this room is over.
                is LeaveReason.Superseded -> Unit // "Ada is back"
                else -> Unit // gone
            }
            // A new membership. Marked when the device came back on the pass its host gave it, after
            // its seat was let go: move whatever you keyed on the mark's `previousId` over to
            // event.member.id (it is null once the host has forgotten the old id). Unmarked, it is a
            // newcomer the host's admission policy let in.
            is MembershipEvent.Joined -> when (event.returning) {
                null -> Unit // a stranger
                else -> Unit // "Ada is back", on her pass
            }
            else -> Unit
        }
    }
}
```

**Intent:** decide whether a host's *refusal* is worth retrying, instead of string-matching the reason.
**Primitive:** `RejectCode` on `FailureReason.Refused` / `AdmissionFailure.Rejected` (`us.tractat.kuilt.session.admit`) — branch on the code and treat anything unrecognised as retryable. The same classifier serves a refused admission and a reconnect the host refused.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#classifyRejectCodeSample -->
```kotlin
public fun classifyRejectCodeSample(reason: FailureReason.Refused): Boolean =
    when (reason.code) {
        // Terminal: the wrong room, a protocol version the host can't speak, a key proof that
        // failed, or another device holding this peer id. The same Hello fails the same way.
        RejectCode.RoomMismatch, RejectCode.ProtocolMismatch,
        RejectCode.BadProof, RejectCode.KeyConflict,
        -> false
        // Transient: the host could not do its own half of the exchange this time.
        RejectCode.HostFailed -> true
        // Anything else, including a code this build has never heard of.
        else -> reason.code.retryable
    }
```

**Intent:** retry with back-off after a failed dial.
**Primitive:** `core.util.ExponentialBackoff` — don't hand-roll a `listOf(1.s, 5.s, 30.s)` delay table.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#retryWithBackoffSample -->
```kotlin
public suspend fun retryWithBackoffSample(random: Random, dial: suspend () -> Boolean) {
    val backoff = ExponentialBackoff(base = 1.seconds, cap = 30.seconds, random = random)
    var attempt = 0
    while (!dial()) {
        delay(backoff.delay(attempt++)) // full-jitter; decorrelates simultaneous retriers
    }
}
```

**Intent:** drive a "reconnecting…" banner, or decide "give up and show an error", from the reason kuilt already observed.
**Primitive:** `MembershipEvent.Partitioned.reason` (`ReconnectReason`) and `HostLost.reason` (`FailureReason`) — don't re-derive your own transient/unrecoverable classification.

Check the `localFabric` tag **before** the reason. Both events carry this peer's own
`Room.localFabric` as it stood when they were emitted, and when that reads `Unavailable` for silence
**you observed yourself**, the event is not evidence about the peer it names — your own end was down,
so their quiet says nothing about them. Skip that check and a joiner whose own radio died renders
"lost the host", which is the bug this pattern used to ship.

One boundary worth knowing before you apply it broadly. `HostLost` is always something you observed,
so the tag always inverts attribution there. `Partitioned` is not always yours: on a joiner in a room
of three or more, the host relays "peer C paused", and that report is authoritative — it reached you
over a link that was working, so an `Unavailable` tag means only that your end was down when you
processed it, not that the report is wrong. Suppress it and C stays shown as present while the host
holds its seat open. The event carries no provenance field and `Room` exposes no host id, so you
cannot tell the two apart from the event alone; in a two-peer session it makes no difference, and in
a larger room scope the check to peers you watch yourself.

Precedence is otherwise readable straight off the event — you never have to correlate two streams by
timestamp. See [the "you are offline" entry](#liveness--presence) for the level behind the tag.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#reconnectBannerSample -->
```kotlin
public suspend fun reconnectBannerSample(room: Room) {
    room.events.collect { event ->
        // The tag inverts attribution only for silence *we* observed — our own detector, or our own
        // link tearing. `HostLost` is always that. `Partitioned` is not: on a joiner in a 3+-peer
        // room the host relays "peer C paused", and that report is host-authoritative — it arrived
        // over a link working well enough to deliver it, so an `Unavailable` tag there says our end
        // was down when we *processed* the report, not that the report is unfounded. Suppressing it
        // would leave C shown as present while the host holds its seat open.
        //
        // The event carries no provenance field, and `Room` exposes no host id, so a consumer cannot
        // tell the two apart from the event alone. In a two-peer session it does not matter (the only
        // peer you watch *is* the host). In a larger room, scope this to peers you observe yourself.
        val ourOwnEndWasDown = when (event) {
            is MembershipEvent.HostLost -> event.localFabric is FabricAvailability.Unavailable
            else -> false
        }
        when {
            // First branch, deliberately: never say "lost the host" when *we* are the ones offline.
            ourOwnEndWasDown -> Unit // "You're offline — check your connection"
            event is MembershipEvent.Partitioned -> when (event.reason) {
                ReconnectReason.LinkTimeout, ReconnectReason.TransportClosed -> Unit // "Reconnecting…"
                ReconnectReason.Backpressure -> Unit // "Connection congested…"
            }
            event is MembershipEvent.HostLost -> when (val reason = event.reason) {
                FailureReason.WindowExpired -> Unit // "Lost the host — rejoin"
                FailureReason.Unrecoverable -> Unit // "Can't reconnect — return to lobby"
                is FailureReason.Refused -> Unit // show reason.message (auth-expired / version, …)
            }
            else -> Unit
        }
    }
}
```

## Liveness & presence

People close laptops, step into lifts, and lose Wi-Fi. When that happens your app has to say
something — "reconnecting…", "waiting for player", or "you're offline" — and *which* of those it says
is most of the problem. Getting it wrong is very visible: a phone that drops its own signal and then
announces "everyone else vanished" has told the user the one thing that isn't true.

kuilt already notices the silence, holds someone's seat open while they are away, and — where the
platform can tell it — knows whether the connection that broke was theirs or yours. Read the state it
publishes instead of building a `lastSeen` map on top of your own traffic.

**Intent:** detect that a peer went silent / is no longer alive; "heartbeat", "lastSeen".
**Primitive:** `HeartbeatPartitionDetector` + `HeartbeatConfig` (`:kuilt-liveness`). Don't hand-roll a `while (true) { delay(); ping() }` loop.

<!-- verbatim from kuilt-liveness/src/commonSamples/kotlin/us/tractat/kuilt/liveness/AgentCookbookSamples.kt#detectSilentPeerSample -->
```kotlin
public suspend fun detectSilentPeerSample(
    link: Seam,
    peerId: PeerId,
    scope: CoroutineScope,
    clock: () -> Instant,
) {
    val detector = HeartbeatPartitionDetector(link, peerId, HeartbeatConfig(), clock)
    detector.start(scope)
    detector.events.collect { event ->
        when (event) {
            is PartitionEvent.PeerUnresponsive -> Unit // pause app processing; reason says why
            is PartitionEvent.PeerRecovered -> Unit // peer came back within the reconnect window
            is PartitionEvent.PeerLost -> Unit // reconnect window elapsed — vacate the slot
        }
    }
}
```

A large frame on a slow link holds up every ping behind it. For up to 10 minutes that costs nobody their place: the detector takes the bytes of
the unfinished frame as a sign of life. It asks the seam for them (`Seam.arrivedFrom`), so a `Seam` that you write over another one has to pass that on.
On a new link after a drop, send what is large only once the room is back (`Resumed`). A large frame ahead of the room's Hello can hold it up for longer than
the host keeps the seat (`reconnectWindow`), and the joiner is then back as a new member.

**Intent:** close a room/table/lobby that never filled; "idle-reap a session nobody joined", "nobody ever showed up", "expire an abandoned table".
**Primitive:** `SoloDeadlineDetector` + `SoloDeadlineEvent` (`:kuilt-liveness`). Don't hand-roll a `launch { delay(timeout); if (peers.size < 2) close() }`. It **emits**, it never closes — reaping policy stays yours.

<!-- verbatim from kuilt-liveness/src/commonSamples/kotlin/us/tractat/kuilt/liveness/AgentCookbookSamples.kt#reapNeverPairedRoomSample -->
```kotlin
public suspend fun reapNeverPairedRoomSample(
    link: Seam,
    scope: CoroutineScope,
    clock: Clock,
    closeRoom: suspend () -> Unit,
) {
    val detector = SoloDeadlineDetector(
        minimumMembers = 2, // this peer plus one — "never paired"
        deadline = 5.minutes,
        clock = clock,
        scope = scope,
    )
    // Feed it the roster on every change.
    scope.launch { link.peers.collect { detector.observeMembership(it) } }
    when (detector.events.first()) {
        is SoloDeadlineEvent.NeverPaired -> closeRoom() // nobody came; reaping policy is yours
        is SoloDeadlineEvent.Paired -> Unit // someone joined in time; the detector is done
    }
}
```

**Intent:** hold a dropped peer's **seat** open for a grace window instead of evicting it — "keep the slot", "reserved", "reconnect window", "don't kick them yet".
**Primitive:** `JoinerReconnectController` (`:kuilt-session`, `us.tractat.kuilt.session.partition`). It *is* the server-side seat-hold: `onPeerUnresponsive` opens the timed window, `onPeerRecovered` closes it when the peer comes back on its own, `tryResume` restores the seat for a returning peer the room has already proven, a `ProvenResume` (right room, window still open, not already spent), and `events` reports `WindowOpened` / `Resumed` / `WindowExpired`. A `SeamRoom` host wires one for you — reach for this directly only when you own the host loop. Don't keep your own `pendingSeats` / `disconnectedAt` map.

> **If you implement this interface yourself, echo the detection instant.** Every `WindowOpened` and `WindowExpired` you emit must carry, as `detectedAt`, the exact `at` you were handed in `onPeerUnresponsive` for the drop that opened the window — unchanged, including on a later announcement that extends that same window. It names *which partition episode* the deadline is for, and the room drops any announcement whose episode is not the one it currently holds; a freshly-read clock would name *when you announced*, which is precisely the ambiguity it exists to remove, and every one of your refinements would be discarded (look for `room.window.stale-episode` at `debug`). Nothing checks this at compile time.

> **You never see a forged resume.** A `ProvenResume` has an `internal` constructor, and the room builds one only after its own check: the joiner proved the device key that seat was admitted under (#3159), and the seat is a current member's. Don't check it yourself. The room reads `WindowNotYetOpen` as a seat still held and restores it anyway, and any other refusal as a seat that is gone.

> **And disarm on `onPeerRecovered`.** Most peers come back without ever being restored — a blip is restored by the liveness detector alone, so `tryResume` is never reached and `onPeerRecovered` is the only thing that tells you the seat is occupied again. A `WindowExpired` you emit afterwards is not cosmetic: the room fans it out as an authoritative `Farewell`, so a healthy member is evicted from every roster but the host's, with no re-admit path behind it. Close the window there; do not route it through `expire`, which *is* an expiry. The room refuses such an expiry anyway (`windowExpired.suppressed … reason=recovered` at `info` is the tell), but that is a backstop, not the contract.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#holdTheSeatOpenSample -->
```kotlin
public suspend fun holdTheSeatOpenSample(
    controller: JoinerReconnectController,
    dropped: PeerId,
    nowEpochMs: Long,
) {
    // The peer's link dropped: open (or refresh) its reconnect window rather than evicting.
    controller.onPeerUnresponsive(dropped, at = nowEpochMs)
    controller.events.collect { event ->
        when (event) {
            // The seat is reserved until event.expiresAt.
            is JoinerReconnectEvent.WindowOpened -> Unit
            // It came back in time — push an application-state snapshot to event.peerId.
            is JoinerReconnectEvent.Resumed -> Unit
            // Window elapsed; the seat is released and MembershipEvent.Left(PartitionExpired) follows.
            is JoinerReconnectEvent.WindowExpired -> Unit
        }
    }
}
```

> **Which one?** `SoloDeadlineDetector` answers *"did anyone ever join?"* — it disarms
> permanently on first pairing, so a room that fills and later empties emits nothing more.
> `HeartbeatPartitionDetector` answers *"is this peer, who **was** here, still alive?"*.
> Every `PartitionEvent` names a `peerId`; "nobody ever came" has no peer to name, which is
> why the never-paired case is a separate type rather than a `PartitionEvent` variant.

**Intent:** show a peer as **paused** (seat held) rather than gone — a greyed-out avatar, "reconnecting…", "waiting for player".
**Primitive:** `Room.roster` + `Member.liveness` (`:kuilt-session`) — the **level**, and what to key your UI on. `Room.events` (`MembershipEvent.Partitioned` / `WindowOpened` / `Recovered`) is the *notification* that it moved. Don't build a `lastSeen` map on top of application traffic.

The roster entry reads `Liveness.Partitioned(since, windowExpiresAt)` for as long as the seat is
held, so the countdown you display needs no event replay, and a late subscriber reads the current
state rather than missing the `Partitioned` that announced it. It reads the same way on **both**
roles — a joiner watching its host, and a host watching a joiner — so you do not need a different
strategy per role. Where the two surfaces can differ, the level is the one to trust: it is never
*staler* than an event, though during a rapid flap it can already be **ahead** of the one you are
handling. Two corollaries worth spelling out:

- **Don't key the un-grey on `Recovered` vs `Resumed`.** They differ by role and by recovery path,
  so either one alone leaves a real case hanging, and a joiner admitted afresh hears `Readmitted`
  instead of either. The level clears on all three.
- **A later `WindowOpened` for the same peer supersedes an earlier one.** A dropped link can
  re-open (refresh) its window, and the host also fans out its own authoritative deadline — so hold
  the latest `expiresAt` rather than assuming the first is final. Reading `windowExpiresAt` off the
  roster sidesteps the question entirely.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#observePausedPeersSample -->
```kotlin
public suspend fun observePausedPeersSample(room: Room) {
    // room.roster.value.filter { it.liveness is Liveness.Partitioned } is the same fact, pull-style —
    // and each Partitioned carries windowExpiresAt, so the countdown needs no event replay.
    room.events.collect { event ->
        when (event) {
            is MembershipEvent.Partitioned -> Unit // grey the seat out — this peer's link dropped
            // Held until event.expiresAt — but a later WindowOpened for the same peer supersedes
            // this one (a more authoritative deadline arrived), so keep the latest, not the first.
            is MembershipEvent.WindowOpened -> Unit
            is MembershipEvent.Recovered -> Unit // it returned inside the window — un-grey it
            // Gone for good: Normal (clean), PartitionExpired, or Unobserved (it left while this room's
            // link was down). Superseded(by) is the same device back under a new peer id: move
            // whatever you keep by peer id over to `by`, not delete it.
            is MembershipEvent.Left -> Unit
            else -> Unit
        }
    }
}
```

> These events mean the same thing on **every** member, whatever the topology underneath.
> Liveness is detected locally, which is enough on a mesh but blind on a star — so the host
> also sends every member a signed notice when somebody pauses, comes back or leaves (#1557, #4426). Receipt is idempotent: a peer that detects the drop itself *and*
> receives the fan-out emits one event, not two. A peer that says `Hello` again and proves the same
> key gets its held seat back: the host emits `Resumed` once per partition, the peer emits it for
> itself, and every other member sees `Recovered` (#2908, #3215). If its seat was already released, they see `Left` and then `Joined`.

**Intent:** the same pause/resume presence, but your session is a **game** bootstrapped over a room — "how do I know a player dropped?" should have one answer for a game and a room, not two.
**Primitive:** `RoomGameSession.presence` + `RoomGameSession.roster` (`:kuilt-game`). Bootstrap the game with `gameOverRoom(adoptedRoom)` and it returns a `RoomGameSession` whose `presence` **is** `room.events` and whose `roster` **is** `room.roster` — the exact `MembershipEvent` + `Member.liveness` vocabulary above. Don't hand-wire a `room.events` → game-presence adapter (and don't infer presence from Raft roster churn — that is where a "premature Resumed" lives). Presence here is **link liveness**: a `Resumed` a few seconds after a drop can be a legitimate link heal, so layer human "seated / away" state on top. `gameOverRoom` owns the room — tear both down with `RoomGameSession.close`, never `room.leave()`. See the compiled `sampleGameOverRoom` (`kuilt-game/src/commonSamples/kotlin/us/tractat/kuilt/game/GameSamples.kt`).

**Intent:** say "**you're** offline" instead of "everyone else vanished" — a "your connection dropped" banner, and deciding whether a peer's silence is really about *them*.
**Primitive:** `Room.localFabric` + `MembershipEvent.LocalFabricLost` / `LocalFabricRestored` (`:kuilt-session`). Every other member of the presence vocabulary names *somebody else*, so a device that loses its own network attributes the outage to its peers — and in a two-peer session the two cases are indistinguishable from peer-side observation alone. `localFabric` publishes the fact the transport already knew. Don't reach past `Room` into a transport-specific path monitor, and don't try to tell the cases apart by racing timestamps between two flows.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#localFabricBannerSample -->
```kotlin
public suspend fun localFabricBannerSample(room: Room) {
    // Bind the banner to the LEVEL, not to the edges. A StateFlow replays its current value to a late
    // collector, so this cannot miss a drop that happened before you subscribed, and it keeps the UI
    // reading the authoritative surface rather than a notification that may already be superseded.
    room.localFabric.collect { availability ->
        when (availability) {
            FabricAvailability.Available -> Unit // no banner
            is FabricAvailability.Unavailable -> Unit // "You're offline" — this room's fabric, not the device
            is FabricAvailability.Unknown -> Unit // kuilt cannot tell on this fabric — say nothing
        }
    }
    // The edges are for things a level cannot express — logging the transport's own words, or firing a
    // one-shot. Only transitions into Unavailable and into Available emit; a move into Unknown emits
    // nothing, because "we stopped being able to tell" is not a loss. Re-read the level when handling
    // one: under a rapid flap the level may already be ahead of the edge in your hand.
    room.events.collect { event ->
        when (event) {
            is MembershipEvent.LocalFabricLost ->
                Unit // event.reason is the transport's own words; room.localFabric.value is the truth now
            is MembershipEvent.LocalFabricRestored -> Unit // may arrive with no preceding Lost
            else -> Unit
        }
    }
}
```

Five things to know before you bind this to a UI:

- **On `:kuilt-websocket` you have to wire the observer — it is off by default.** Pass one to the
  loom: `KtorClientLoom(httpClient, connectivity = androidConnectivityObserver(context))` on Android,
  `appleConnectivityObserver()` on iOS/macOS, or `browserConnectivityObserver()` on wasmJs. Without it
  the loom uses `UnobservedConnectivity` and every room over it reads `Unknown` forever, which is honest but useless for a banner. You own the
  observer's lifetime — `close()` it when the looms built from it are done. On the desktop JVM there
  is deliberately nothing to wire; don't synthesise reachability from socket state, because that
  reports the **relay's** health as the **device's** and those are different questions (the second is
  peer liveness — see the entry above).
- **It is session-scoped, never device-scoped.** A `Room` rides exactly one fabric, so this only ever
  means *"my end of **this room's** fabric."* A peer in two rooms over two fabrics has two independent
  values and neither speaks for the other; kuilt has no device-level registry. A room over a bonded
  `CompositeSeam` reports `Unavailable` only when **every** woven ply is down.
- **`Unknown` is a real third answer, and it is still a common one.** Only a fabric wired to an
  observer that watches its own reachability can give you a live yes or no; the lanes without one
  honestly report `Unknown`, meaning *kuilt cannot tell on this fabric*. Treat it as no information,
  never as either answer, and expect it rather than treat it as an error. It is also **per target,
  not per fabric**: `kuilt-websocket` watches Android's `ConnectivityManager` and the browser's
  `navigator.onLine`, while the desktop JVM has no portable observer and honestly says nothing — so
  one lane can answer on one platform and shrug on another. Which lanes have an observer changes as
  they are wired up one at a time, so ask the fabric rather than read a list: `capability.watchesPath` says yes, or no
  and why.
  [architecture.md](../architecture.md#watchespath--fabrics-without-a-path-observer) explains
  what earns a yes.
- **`Partitioned` and `HostLost` carry the same value as a tag**, captured at the instant they were
  emitted, which is what makes precedence readable from the stream. When the tag is `Unavailable` for
  silence *you* observed, that event is not evidence about the peer it names. `HostLost` always is
  yours; a `Partitioned` relayed by the host about a third peer is **not**, and stays authoritative —
  see [the reconnect-banner entry](#rejoin--reconnect) for where that boundary falls and why the event
  alone cannot tell you which side of it you are on.
- **The level is authoritative; the edges are notifications.** `Room.localFabric` is a `StateFlow`, so
  a late collector cannot miss a drop, while the events only announce transitions *into* `Unavailable`
  and *into* `Available` — a move into `Unknown` emits nothing. A `LocalFabricRestored` can therefore
  arrive with no preceding `LocalFabricLost` (a room whose fabric was already down when it was built),
  and the level can legitimately be *ahead* of the edge you are handling during a rapid flap. On a
  bonded `CompositeSeam` the **tag** is best-effort when every transport drops inside one dispatch
  window (#1778): re-read `Room.localFabric` at handling time if a decision must be certain.

### Who is nearby, before any room

**Intent:** a hostless lobby that lists the people around you, where a name goes soon after its owner walks off, even on a phone with no link to them. "Online now", "nearby players", "ghosts in the lobby", a TTL that a relayed heartbeat keeps restarting.
**Primitive:** `LeasedPresence.open` (`:kuilt-presence`), then `publish`, `live` and `leave`. Each device signs a heartbeat every third of a lease, 15 s by default. Devices relay each other's over a `GossipSeam` of its own, so don't build one, and a reader drops the row one lease after its last heartbeat arrived.

<!-- verbatim from kuilt-presence/src/commonSamples/kotlin/us/tractat/kuilt/presence/PresenceSamples.kt#sampleLeasedPresence -->
```kotlin
val presence = LeasedPresence.open(
    channel = mux.channel("presence"),
    key = key,
    board = "chess/lobby",
    scope = scope,
    random = random,
    wallClock = wallClock,
    timeSource = timeSource,
)
presence.publish(nickname.encodeToByteArray())
try {
    presence.live.collect { devices -> show(devices.values.map { it.value.decodeToString() }.sorted()) }
} finally {
    presence.close()
}
```

- **A row is a hint, never admission.** The signature says who wrote it, not when. Someone who recorded a device's heartbeats can play them to a newcomer, for up to one lease each. Let a `Room` admit people, since it checks a fresh proof of the key.
- **Give it a channel of its own**, with the same channel and board names on every device. It reads the whole channel, and `close()` closes it.
- **`close()` says no goodbye.** Call `leave()` first, and the row goes at once. `leave()` waits for its goodbye to be sent, for a third of the lease at most.
- **A newcomer's list starts empty** and fills over about a third of a lease. This device is never in its own `live`.
- **Not for the players in a game**, which is `Room.roster` above, nor for cursors and typing among devices that are all linked to each other, which is [`EphemeralMap`](replication.md#replicated-data).

## Per-member frames

**Intent:** read one member's frames in its own coroutine — a per-peer channel, a host that attaches each member as the roster shows it, a `room.incoming.filter { it.sender == peer }` — without losing what that member sent before you started reading, such as its first hello.
**Primitive:** `Room.incomingFrom(member)` (`us.tractat.kuilt.session`). A room admits and routes before a `host { onRoom }` consumer runs, so a per-member collector of `incoming` subscribes after that member's first frame by construction, and the frame is gone (#2802). `incomingFrom` holds the member's frames from the instant it is admitted and is per admission: the flow completes when the member leaves, and a member admitted again gets a fresh inbox. A claim for a peer with no current admission completes at once, exactly as an admission that has just ended does. A room that has called `leave` lists nobody, and its roster empties before these flows complete, so a flow that completes while its member is still listed always means a newer admission. It is never silently lossy — when frames cannot be held (the inbox overflowed before anyone claimed it, or the collector fell behind) the flow fails with `FramesLost`, carrying how many frames went and which of the two it was. A consumer that never reads per-member frames builds its rooms with `SeamRoomFactory(memberInboxCapacity = 0)` and holds nothing. **That failure is terminal for the admission**: every later read of it fails the same way and nothing restarts the stream, so treat the member as lost — evict it, or let its session drop and re-join, which is a new admission. Collect it from one coroutine at a time; a second concurrent collection throws, including one started straight after `cancel()` — `cancelAndJoin` the previous collection first. A collection that is cancelled leaves every frame its collector had not received for the next one; a frame your own pipeline did receive is yours, at-most-once as for any Flow. That includes any operator that takes frames ahead of you — `buffer`, `flowOn`, `conflate`, `produceIn`, `shareIn` / `stateIn` — which loses what it holds when cancelled, so the guarantee stops at the first one.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#perMemberFramesSample -->
```kotlin
public suspend fun perMemberFramesSample(room: Room, member: PeerId, onFrame: suspend (ByteArray) -> Unit): Boolean =
    try {
        // Held from admission: frames the member sent before this line are still delivered, in order.
        // Not `room.incoming.filter { it.sender == member }`, which loses whatever was routed first.
        room.incomingFrom(member).collect { onFrame(it.payload) }
        true // the admission ended; a member admitted again gets a fresh inbox, so call this again
    } catch (_: FramesLost) {
        false // never silent, and terminal for this admission: treat the member as lost
    }
```

**Intent:** tell the host's frames from another member's, or send something to the host and nobody else.
**Primitive:** `Room.hostId` (`us.tractat.kuilt.session`). A host reads its own `selfId`. A joiner reads null until it is admitted, then the peer that admitted it, for the life of that room. Compare it with `RoomFrame.sender`, or pass it to `Room.sendTo`; `broadcast` reaches every member. Don't take the first sender you hear for the host, and don't ship the host's id in your own hello.

## A last frame before leaving

**Intent:** send one more frame and then leave — the host's game-over, a departing player's goodbye — and you are reaching for a `delay` between the two, or wondering why the far side sometimes misses that frame.
**Primitive:** `Room.flush(timeout)` (`us.tractat.kuilt.session`), or `Seam.flush(timeout)` one layer down, answering a `FlushOutcome` (`us.tractat.kuilt.core`). A send that returned has only been accepted. The frame can still be queued on this device, and `leave` and `close` wait for nothing, so they can close the link under it. Measured on real transports, a frame sent just before a close survived 10 of 60 times on WebSocket. A `delay` only guesses. `flush` waits until a `leave` or `close` cannot throw away what was accepted before it, up to your timeout.

**Keep your `delay` or an acknowledgement until your fabric answers.** Some rooms today answer `Unsupported`, and deleting a working `delay` on one of them just loses the frame sooner. What confirms a drain today, a list that only grows:

- `LinkSeam` (`greeted()`, `identified()`) and a mesh (`peerMesh`, `hubMesh`), over a WebSocket, TCP or WebRTC. A mesh waits for every peer.
- `NwSeam`, the mesh over Apple's Network.framework. It waits for every peer too.
- `InMemoryLoom`.

An OkHttp client, a browser's data channel and Network.framework cannot tell what they still hold. There the far end's kuilt reports what it has read, and `flush` waits for that: a round trip and up to 0.1 s more. So a member whose app has stopped reading can hold it up. Without such reports, from a far end that does not pace the link, it is `Unsupported`.

Everything else answers `Unsupported`, including a room on `RoomHubSeam`. Most do so straight away. Call it before you leave anyway: a seam with a queue of its own empties that first, and a close throws the queue away.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#flushThenLeaveSample -->
```kotlin
public suspend fun flushThenLeaveSample(
    room: Room,
    member: PeerId,
    lastFrame: ByteArray,
    delayYouHadBefore: Duration,
): Boolean {
    room.sendTo(member, lastFrame)
    val outcome = room.flush(2.seconds)
    // Some rooms answer Unsupported today, at once. Keep your delay or an ack until your fabric answers.
    if (outcome == FlushOutcome.Unsupported) delay(delayYouHadBefore)
    room.leave()
    return when (outcome) {
        FlushOutcome.Drained -> true
        // Not proven, not lost. This fabric cannot tell, a link stalled, or the room already ended.
        FlushOutcome.Unsupported, FlushOutcome.TimedOut, is FlushOutcome.Failed -> false
    }
}
```

- **`Drained` is not receipt.** It means a `leave` or `close` that follows goes out behind the frames, so it cannot be what throws them away on this device. They can still be in the transport library's own queue: close the seam or leave the room rather than closing the `HttpClient` or exiting straight after, which can still lose them (read from the source, not run). The link can still die on the way. If you need to know the frame arrived, have the other member answer.
- **It covers a member that reads slowly, or is still sending.** Its own send fails on the link your close ended, and it still reads what you sent. A member that runs an older kuilt stops reading there, and can lose the tail. With such members about, have the last frame acknowledged.
- **`Unsupported` is an honest answer you will meet.** A fabric that cannot tell says so, and a seam written before `flush` existed says so by default. Decide what your caller does then; do not treat it as success.
- **A member that leaves meanwhile does not count.** It took its frames with it, so your `leave` cannot lose them, and one phone that goes does not hide that the others were served. The roster tells who left. `NwSeam` still answers `Failed` for it.
- **`TimedOut` costs nothing.** The room stays up and the frames stay queued. One member's stalled link is enough to reach it, and leaving afterwards may lose those frames.
- **It covers what came before it.** A frame sent after `flush` begins is not waited for, so a busy sender cannot starve it, and `Drained` does not mean the queue is empty. Frames the room forwards for other members are best-effort, and a dropped one does not fail a flush.
- **The farewell a later `leave` sends is not covered**, because that frame does not exist yet.

## Host election & the lobby

**Intent:** several peers are connected and one of them has to host — and then that one walks out before the session starts.
**Primitive:** `SeamRoomFactory.electLobby(pattern, priority)` → `ElectionLobby` (`:kuilt-session`). Every peer computes the same `electHost(peers, priorities)`; the elected one calls `start()`, the rest call `awaitRoom()`.

**Choosing who hosts is the `priority`, not the peer id.** Apps used to bias the election by giving the peer that should host a low peer id. A peer id derived from a key cannot be chosen, so `electLobby` takes a required `priority`: the highest one hosts, and among peers tied at it the lowest id hosts, as before. Pass 0, the neutral value, everywhere you have no preference. Each lobby tells every peer its priority (`ElectionLobby.priorities`); a peer that has not yet, or runs a build from before `ProtocolVersion` 10, counts as 0. An announcement only ever raises a peer, so it never makes you the host; only a peer leaving does. A peer that leaves is forgotten, so one that returns under the same id is heard afresh. **A nonzero priority in a room with a v9 peer elects nobody until that peer leaves:** the v9 peer elects by id alone, the room never splits, but `start()` keeps retrying, and nothing tells an app before admission that a peer runs v9. Every in-repo caller passes 0, which both rules agree on.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/election/ElectionPrioritySamples.kt#electLobbyWithPrioritySample -->
```kotlin
public suspend fun electLobbyWithPrioritySample(factory: SeamRoomFactory, onMains: Boolean): ElectionLobby =
    factory.electLobby(Pattern("table-7"), priority = if (onMains) 1 else 0)
```

`awaitRoom()` returns a sealed **`ElectionOutcome`**, not a bare `Room`, and the case that catches people is `BecameHost`: the peer that was hosting left the roster, so this peer is now the elected host — the seam is healthy and the other members are still parked on it. **The recovery is `start()` on the SAME lobby.** Re-running `electLobby(...)` starts a second lobby beside this one: on most looms that is a *fresh* seam, which strands them, and `NwLoom`, which holds one session, answers with this same seam for both lobbies to read; `leave()` first closes the shared seam and collapses them (#1483).

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#handleEveryElectionOutcomeSample -->
```kotlin
public suspend fun handleEveryElectionOutcomeSample(lobby: ElectionLobby, admission: HostAdmission): Room? =
    when (val outcome = lobby.awaitRoom(memberName = "Player 2")) {
        is ElectionOutcome.Adopted -> outcome.room
        // The hosting peer left and this peer is now the elected host, with the co-members still
        // parked in their own awaitRoom on the SAME seam — so they ack this freeze round at once.
        // Re-running electLobby(...) would start a SECOND lobby beside this one, which strands them on
        // most looms; calling leave() first would close the shared seam and collapse them.
        ElectionOutcome.BecameHost -> lobby.start(memberName = "Player 2", admission = admission)
        // A genuine mid-2PC collapse: the co-electors are gone. Retryable — leave this lobby, then
        // re-run electLobby(...). A lobby left open stays on the mesh and can hold a host's start().
        is ElectionOutcome.Torn -> {
            lobby.leave()
            null
        }
    }
```

`awaitRoom` suspends indefinitely while the lobby is simply empty or still weaving in, or while the elected host is alive and has not called `start()` — that is a lobby doing its job, not a collapse, and the weave-in case is why `host == selfId` on its own does **not** mean you were promoted (during weave-in you are momentarily the lowest id you can see). An app that wants a limit sets its own: cancel the call, then `leave()`.

**Abandoning a lobby requires `leave()`.** A lobby left open stays on the mesh, and it answers its peers' heartbeat pings until its own election collapses. So a host's `start()`, which has no overall bound, keeps retrying for an acknowledgement from a member that has walked away without leaving.

## A room on a channel of a woven seam

**Intent:** a device holds one woven seam, with a lobby on it, and a table's room has to ride that same seam rather than weave another.
**Primitive:** `NamedMux.loom(nameOf)` (`:kuilt-core`), a `Loom` that weaves nothing and hands out the mux's channel `nameOf(rendezvous)`. Build a `SeamRoomFactory` over it and `host`, `join` and `adopt` as usual: each table rides its own channel, and the lobby another.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ChannelRoomSamples.kt#tableChannelsSample -->
```kotlin
public fun tableChannelsSample(mux: NamedMux): Loom =
    mux.loom { rendezvous ->
        when (rendezvous) {
            is Rendezvous.New -> "table/${rendezvous.pattern.sessionName}"
            is Rendezvous.Existing -> "table/${rendezvous.tag.sessionName}"
        }
    }
```

- **Weaving again is the same channel.** A joiner's resume weaves again and gets the handle it holds, which heals when the seam heals in place and tears for good when the seam does. A room that leaves closes its channel, and the next weave of that name opens a fresh one, so a device can sit down at a table again.
- **A channel presents the seam's own id.** A weave that chooses another id throws `IllegalArgumentException`, and so does a room acting as a persona, which derives an id per room. Over one seam, every table this device sits at shows the same id.
- **A channel's peers are every peer of the seam,** whether or not it opened that channel. A room seats by admission, so that is harmless to `host` and `join`. `electLobby` over a channel elects among every peer of the seam, and commits only once each of them takes part.
- **Host first, then tell the lobby.** A mux drops a frame for a channel nobody has opened, and a joiner says its `Hello` once. So the host hosts the room, which opens `table/<id>`, before it tells the lobby the table exists, and a seat joins only on the host's own word. The channel is then open before any seat can know to send to it. A seat that joins on anyone else's word, such as the device that pressed Start, can send before the host's room opens, lose its `Hello`, and time out.
- **One room per channel.** Two rooms on one open channel read one stream, and each frame reaches only one of them. Host or join a name once per device until that room leaves.

## Testing a room host

**Intent:** you are writing your own `RoomHost`, or wrapping a shipped one, and want to know it hands rooms to `onRoom` and takes them back the way the shipped hosts do. Don't hand-roll a test per host for "the room is left when the scope is cancelled".
**Primitive:** subclass `PerConnectionRoomHostConformanceSuite` (`:kuilt-conformance`) for a host that opens one room per accepted connection, or `SingleRoomHostConformanceSuite` for a host that opens one room and hands it out once. Both are the only arms of `RoomHostConformanceSuite`, so you pick the arm your host is and get only the cases that apply to it.

What it pins, for both arms: cancelling the scope that runs `start()` ends every handler still running and leaves every room. A per-connection host leaves a room once its handler returns or fails, and goes on accepting. A single-room host's room stays live after its handler returns, and a handler failure fails `start()`. What a tear does to a handler that is still running is not pinned by these cases.

A room counts as left when its channel views read `Torn`. Your `connect` has to keep the client connected for the whole case and must never redial; `SeamRoomFactory.adopt(seam, AdoptRole.Joiner)` builds a client that stays connected and never redials.

<!-- verbatim from kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/LoomRoomHostConformanceTest.kt#LoomRoomHostConformanceTest -->
```kotlin
class LoomRoomHostConformanceTest : SingleRoomHostConformanceSuite() {
    override fun newHarness(scope: CoroutineScope): HostHarness {
        val loom = InMemoryLoom()
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(0) }
        val admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
        val clients = SeamRoomFactory(loom, scope, clock, fakeKeyStore(1), actAs = { ActAs.Device }, deviceId = { "client" })
        return HostHarness(
            host = LoomRoomHost(loom, Pattern("room-host"), fakeKeyStore(0), actAs = { ActAs.Device }, admission, clock),
            connect = { clients.adopt(loom.join(InMemoryTag("room-host")), AdoptRole.Joiner) },
        )
    }
}
```

## Device identity & return

**Intent:** recognise a device when it comes back — a phone that dropped off the Wi-Fi, an app that was closed and reopened — and you are reaching for a device id the device tells you, a token you mint and hand out, or a hand-rolled public-key fingerprint.
**Primitive:** `DeviceKeyStore` (`us.tractat.kuilt.identity`, `:kuilt-identity`). A device is recognised only if it comes back with the same key, so the key has to outlive the app; this is where it lives. `deviceKey()` makes the key on the first call and returns the same one on every call after, concurrent first calls included. `keepGrant` keeps the newest grant per host and scope — an older one from the same host for the same scope is ignored, while a pass into another room from the same host, or one from another host, sits beside it — and `grants()` reads them back. A grant issued at the same instant as the held one is ignored too, so a replayed or reordered copy cannot displace it. A room keeps passes itself: the renewals its host sends while the device stays connected through `keepGrant`, and the pass on the `Welcome` answering the device's own latest Hello through `keepFreshGrant` (`@IdentityInternalApi`), which also gives up a held pass dated more than `GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS` after it — one the host would refuse as `NotYetValid`. An app calls `keepGrant` only outside a room. Do not hand-roll a key file or a "remember this device" token beside it. Take the store as a parameter: `InMemoryDeviceKeyStore()` keeps everything in memory and forgets it with the process, which is right for tests and for an app that has chosen not to be recognised; a platform store keeps the key across launches (below). Keeping a pass also drops the held passes that ran out, judged by the store's clock, and `InMemoryDeviceKeyStore()` and `fakeKeyStore(index)` read the system clock, which calls a pass dated in virtual time long expired: a test on virtual time that holds passes in more than one slot builds `InMemoryDeviceKeyStore(clock)` or `fakeKeyStore(index, clock)` on a clock reading that time.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceKeyStore -->
```kotlin
internal suspend fun sampleDeviceKeyStore() {
    // One store per device. This one forgets with the process; a platform store keeps the key on disk.
    val store: DeviceKeyStore = InMemoryDeviceKeyStore()

    // The key is made on first use, and every call after returns the same one.
    val me = store.deviceKey()
    check(store.deviceKey().id == me.id)

    // A host lets this device back in; the device keeps the newest pass per host and scope.
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    val first = Grant.issue(host, me.id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = now + 3_600_000)
    val renewed = Grant.issue(host, me.id, GrantScope.AnyRoomOfIssuer, issuedAt = now + 1_800_000, notAfter = now + 5_400_000)
    store.keepGrant(renewed)
    store.keepGrant(first) // older than the one held from this host: ignored
    check(store.grants() == listOf(renewed))
}
```

**The app's own device id goes on the factory, beside the key store.** A `SeamRoomFactory` that joins takes a required `deviceId: () -> String` and reads it once at every `join`, joiner `adopt` and lobby `awaitRoom`, so every join names its device and a join after the app minted a new id (an account wipe) sends the new one. The host records it as the member's `MemberIdentity.deviceId`. A room acting as a persona (`ActAs`, below) sends the persona's own id instead and does not call the provider, and one acting as an ephemeral persona sends no id at all. An empty id is refused like an unsignable one, because a proof signs `""` exactly as it signs no id. Do not hand-roll a wrapper that makes every client factory pass one, or a guard against building a factory outside it: the constructor already refuses to build one without it. A device that only hosts — a server, a relay — builds a `SeamHostRoomFactory`, which takes no device id and has no `join`.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#returnIsAutomaticSample -->
```kotlin
// One store per device, opened once at launch and shared by every room: it IS the device. In an
// app that is DeviceKeyStore.platform(…); a fresh InMemoryDeviceKeyStore() every launch makes a
// new device every launch, and nothing comes back. Beside it, the app's own id for the device,
// read at every join, so a join after the app minted a new id sends the new one.
val factory = SeamRoomFactory(loom = loom, scope = scope, clock = clock, deviceKeyStore = keyStore, actAs = { ActAs.Device }, deviceId = deviceId)
```

**Keeping it across launches:** `DeviceKeyStore.platform(appId, …)`, one per platform. Do not hand-roll a key file, a PKCS#8 export or a "device id" saved to preferences. On the desktop JVM it is `DeviceKeyStore.platform("my-app", directory)` (a `FileDeviceKeyStore` over `directory/my-app`): the key is a JWK file only this user can read, read back with a sign-then-verify self-test, and the grants sit beside it. A damaged key file — truncated, edited, or two halves of different keys — is moved aside to `device-key.jwk.refused-<n>` and replaced with a new key and one warning in the log, never a throw, so the app carries on as a new device; `forget()` (below) is how to start again on purpose. A key file that is there but cannot be read — no permission, a link loop, an I/O error — throws `IOException` instead: that is not damage, and replacing it would change the device's identity over a passing fault. Two `platform` calls, or two processes, over one directory are one device. kuilt does not pick the directory: pass one that outlives the app and never travels to another machine, because a copied key makes two machines one device — `%LOCALAPPDATA%` on Windows (never the roaming `%APPDATA%`), `$XDG_STATE_HOME` on Linux, and on macOS `~/Library/Application Support/<app>` (see the macOS trade below).

On iOS and macOS it is `DeviceKeyStore.platform("my-app")`, and each picks its own place. On iOS the key is a Keychain item (service `us.tractat.kuilt.identity.my-app`) kept `AfterFirstUnlockThisDeviceOnly` and never synced, so iCloud Keychain and a restored backup never carry it to another phone; a restored phone is a new device, on purpose. On macOS the key is a `0600` JWK file in `~/Library/Application Support/my-app/kuilt-identity`, not the Keychain. Both read the key back with the same self-test and replace a damaged one with a warning, never a throw; a Keychain that cannot answer yet (before the first unlock after a restart) or a key file that cannot be read throws `IllegalStateException` and keeps the key. The grants sit in Application Support on both.

**The macOS trade, for this store and the desktop JVM one alike:** Time Machine backs up Application Support and Migration Assistant copies it to a new Mac, which is then the same device as the old one until one of them calls `forget()`. Excluding the folder from Time Machine (`tmutil addexclusion`, or `NSURLIsExcludedFromBackupKey`) stops a migration from that backup carrying the key, but also loses the key when this same Mac is restored from it, and does not stop a direct Mac-to-Mac migration. kuilt's macOS store does not exclude it; an app that would rather a restore make a new device can.

On Android it is `DeviceKeyStore.platform("my-app", context)`, from API 31, kuilt's `minSdk`. The key is an Android Keystore key under the alias `kuilt-identity-my-app`, made for signing alone, so its private half never leaves the Keystore and kuilt never sees it; the grants sit in `context.noBackupFilesDir/kuilt-identity-my-app`. Neither travels with a backup or a phone-to-phone transfer, so a restored phone is a new device, on purpose. Each launch signs a fixed message and checks it under the name the key's certificate gives. A key not on P-256, one that fails the check, or one the Keystore blames (permanently invalidated, not found, corrupted) is deleted and replaced, with one warning carrying the Keystore's error. A failure the Keystore says will pass — transient, or a wait for the user — throws `IllegalStateException` and keeps the key, however long it lasts. Any other failure, a system error included and every failure below Android 13, throws and keeps the key too, until the Keystore has been failing for an hour with no good read in between; then a throwaway key is tried, and the device key is replaced only if that works and the device key then fails again. "No key" from the Keystore is a first launch, and a key is made at once.

In the browser (wasmJs) it is `DeviceKeyStore.platform("my-app")`. The key is a WebCrypto P-256 key made non-extractable, so the page can sign with it and no script, kuilt's included, can export its private half; the `CryptoKeyPair` itself is kept by structured clone in the IndexedDB database `kuilt-identity-my-app`, with the grants beside it. Every tab and worker of the origin shares it and is one device; a Web Lock of the database's name orders first-key creation across tabs. Clearing the site's data, or `forget()`, is how to start again, and another browser profile or a private window is another device. Each load signs a fixed message and checks it under the name the stored public half gives; a record that is not a non-extractable ECDSA P-256 pair, or fails that check, is overwritten with a new key and one warning. A database that cannot answer — upgraded by a newer page (`VersionError`), a closing connection, a full disk — throws `IllegalStateException` and keeps the key. So does a key the browser cannot decrypt, while the key that wraps it, on Apple platforms in the keychain, is out of reach: that is never "no key". It needs a secure context (`https:` or `localhost`).

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceKeyStoreRemembers -->
```kotlin
internal suspend fun sampleDeviceKeyStoreRemembers(openAtLaunch: suspend () -> DeviceKeyStore) {
    // At launch the app opens its platform store, e.g. DeviceKeyStore.platform("my-app", dir) on the desktop.
    val today = openAtLaunch()
    val me = today.deviceKey()
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    val pass = Grant.issue(host, me.id, GrantScope.Room("table-7"), issuedAt = now, notAfter = now + 3_600_000)
    today.keepGrant(pass)

    // The app is closed, and opened again tomorrow: the same device, still holding its pass.
    val tomorrow = openAtLaunch()
    check(tomorrow.deviceKey().id == me.id)
    check(tomorrow.grants() == listOf(pass))
}
```

**Making the device a stranger again:** `DeviceKeyStore.forget()`. For account deletion, or an app that wants this device unrecognisable from here on, and you are reaching for deleting the key file, the Keychain item, the Keystore alias or the IndexedDB record yourself. Do not: every store caches the key it read, so a store held in your dependency graph would keep handing the old key to the next room, and the grants you left behind name the old key. A room and a `DeviceProofDialer` present only a pass naming the key their proof is signed by, so a leftover grant is never shown beside the new key; erasing them anyway is defence in depth, and leaves nothing on the device naming the old key. `forget()` erases the grants (every issuer, every scope), then the key and anything the store set aside, such as a refused key file; it returns only once the erase is committed, and the next `deviceKey()` makes a new key with a new `DidKey`. `forget(keep)` spares the persona keys and passes of the personas it names; `PersonaStore.forgetAll(keep)` fills it in, so call that rather than building the `KeptPersona` set yourself. It is idempotent, so a wipe cut short by a kill simply runs it again, and it takes the lock a first `deviceKey()` takes, so a key being made while it runs is either erased or made after it. End every room built on the store first: a `DeviceKey` already handed out, and another store open over the same medium, keep the old key until they are reopened, and a room still ending can keep a fresh pass naming the old key after the erase.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleForgetDevice -->
```kotlin
internal suspend fun sampleForgetDevice(openAtLaunch: suspend () -> DeviceKeyStore) {
    val store = openAtLaunch()
    val before = store.deviceKey()
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    store.keepGrant(Grant.issue(host, before.id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = now + 3_600_000))

    // The person deletes their account. End every room built on this store first, then forget.
    store.forget()
    store.forget() // safe to run again: a wipe cut short by a kill simply runs it once more

    // From here on this device is a stranger: a new key, and no pass from any host, now and after a restart.
    check(store.deviceKey().id != before.id)
    val nextLaunch = openAtLaunch()
    check(nextLaunch.deviceKey().id != before.id)
    check(nextLaunch.grants().isEmpty())
}
```

**Passes for the device and each of its personas:** `DeviceKeyStore.keepGrant`, `grants()` and `forgetGrants(persona, keys)`. You want one host to let back in both the device and the persona it plays as, and you are reaching for a pass map per profile, or a second store per persona. One store holds them all: it keeps the newest pass per issuer, scope and subject, so a persona's pass never replaces the device's, and two personas' passes never replace each other. A pass issued in a persona's name is kept per device that signed it, so a revoked or stale sibling's later pass sits beside a good sibling's rather than replacing it, and the room presents both. A room presents only the passes naming who it acts as (`ActAs`), and a `DeviceProofDialer` only the device's. When a persona is retired its passes are void: `PersonaStore.merge` calls `forgetGrants(persona, keys)` as it takes the retirement in, dropping every pass to or from the persona or one of its keys. A key this device uses for another persona is left out of `keys`, even when the retired persona's statements name it, so the other persona's passes stay. `forgetGrants` erases whatever `keys` names, so leave such a key out yourself if you call it. `forget()` still erases every pass there is.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#samplePassesPerPersona -->
```kotlin
internal suspend fun samplePassesPerPersona(store: DeviceKeyStore, persona: PersonaId, personasKey: DidKey) {
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    val room = GrantScope.Room("table-7")

    // One host lets the device back in, the persona, and the persona's key on this device, which is
    // what a room acting as the persona keeps. One pass per issuer, scope and subject: none replaces another.
    // None of them expires, so keeping one never drops another for having run out.
    val devicesPass = Grant.issue(host, store.deviceKey().id, room, issuedAt = now, notAfter = Grant.NO_EXPIRY)
    val personasPass = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(persona), room, now, Grant.NO_EXPIRY)
    val personaKeysPass = Grant.issue(host, personasKey, room, issuedAt = now, notAfter = Grant.NO_EXPIRY)
    listOf(devicesPass, personasPass, personaKeysPass).forEach { store.keepGrant(it) }
    check(store.grants().size == 3)

    // The persona is retired, which voids its passes. PersonaStore.merge drops them for you when it
    // takes in the retirement, naming the persona's keys but none this device uses for another
    // persona, whose passes stay; this is the call it makes.
    store.forgetGrants(persona, keys = setOf(personasKey))
    check(store.grants() == listOf(devicesPass))
}
```

**Writing your own store** — a Secure Enclave key, an app's own vault: subclass `DeviceKeyStoreConformanceSuite` (`:kuilt-conformance`) rather than writing its tests by hand. Your fixture states once whether the store `KeepsNothing` across a restart or is `Durable`; a `Durable` store supplies one hook per damage it must survive (a corrupt key, a key that fails its self-test, a cleared key, a crash mid-write, unreadable grants) and one that puts the key out of reach without damaging it, and the suite checks that the declared arm is the true one. The suite also checks that `forget()` reaches the medium a reopen reads, not just the store's memory. Damage must be *replaced*; a key the medium cannot read right now — a Keychain locked before first unlock — must be *refused* with a throw, or the device becomes a new one on every launch the condition lasts. The two hooks for states a medium may never reach answer with two arms — `UnreadableKey.Rigged`/`CannotOccur`, `KeyWriteInterruption.LeftResidue`/`AtomicMedium` — and the arm that claims the state carries a probe the suite checks, so a hook that does nothing reds. The store takes a `beforeKeyIsMade` hook, called each time it is about to make a key, which is how the suite counts keys and forces concurrent first calls to overlap. Every store also keeps persona keys, so the suite extends `PersonaKeyStoreConformanceSuite` and takes a second fixture from `newPersonaFixture()`: one whose reopen shares the persona keys' medium even where the device key `KeepsNothing`, with hooks to back it up, fail one write, damage one key and make one unreadable. A persona key the store cannot read must be refused with `IllegalStateException`, carrying the platform's own failure as its cause where there is one, so a persona store hides that one persona and opens the rest. A lock or a listing that fails, or a key holder that refuses every key, is the whole store's failure: throw `PersonaKeyStoreUnavailableException`, which `PersonaStore.open` passes on, hiding nobody. The hooks `breakLock`, `breakListing` and `refuseEveryKey` cause each, or answer `null` where it cannot happen. A record that cannot be *erased* is that one key's failure: `forgetPersonaKey` throws `IllegalStateException`, never your platform's own type, so a forget that cannot finish stops no other persona opening. The hook is `breakErase`.

<!-- verbatim from kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/InMemoryDeviceKeyStoreConformanceTest.kt#InMemoryDeviceKeyStoreConformanceTest -->
```kotlin
class InMemoryDeviceKeyStoreConformanceTest : DeviceKeyStoreConformanceSuite() {
    override suspend fun newFixture(): DeviceKeyStoreFixture =
        DeviceKeyStoreFixture.KeepsNothing { clock, beforeKeyIsMade -> InMemoryDeviceKeyStore.gatedBy(clock, beforeKeyIsMade) }

    override suspend fun newPersonaFixture(): PersonaKeyStoreFixture = object : PersonaKeyStoreFixture {
        private val medium = InMemoryDeviceKeyStore.Medium()

        override suspend fun newStore(): DeviceKeyStore = InMemoryDeviceKeyStore.over(medium)

        override suspend fun reopen(): DeviceKeyStore = InMemoryDeviceKeyStore.over(medium)

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val records = medium.snapshot()
            return PersonaKeyStoreBackup { medium.restore(records) }
        }

        override fun failNextWrite() = medium.failNextWrite()

        override suspend fun damageKey(handle: PersonaKeyHandle) = medium.damage(handle)

        override suspend fun makeUnreadable(handle: PersonaKeyHandle) = medium.damage(handle)

        // A map and a mutex in this process: none of these can fail.
        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        override suspend fun breakListing(): PersonaKeyStoreRepair? = null

        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair? = null

        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        override suspend fun refuseChanges(): PersonaKeyStoreRepair? = null
    }
}
```

**The name:** `DidKey`. The public name of one device's P-256 key, as a W3C `did:key` (always `did:key:zDn…`). One key has exactly one name, so comparing names compares keys, and `verify` checks a signature against it. Read a name that came from outside with `DidKey.parse`: building one, or decoding one with its serializer, where it travels as a plain string, checks only the syntax, and `parse` also checks the point is on the curve. That check is not optional decoration — the JVM's decoder accepts a point that is not on P-256, so without it a name for no key at all would decode there and be refused elsewhere. `verify` goes through the same check and answers `false` on a bad signature or a bad key; it throws only `IllegalStateException`, when this platform's cryptographic provider cannot run at all.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleParseDidKey -->
```kotlin
internal suspend fun sampleParseDidKey() {
    // A device's name, as it arrives from somewhere you do not control: a peer, a QR code, a saved file.
    val received = "did:key:zDnaerDaTF5BXEavCrfRZEk316dpbLsfPDZ3WJ5hRTPFU2169"
    val device = DidKey.parse(received) // syntax, and that the key really is a point on P-256
    check(device.value == received)
    check(device.compressedPoint().size == 33)

    // Well-formed but naming no key at all: refused the same way on every platform.
    val noSuchKey = "did:key:zDnaeQRy3dcKsKa1zmKtVKsTy3m2HYoQnFnfKuxD6HfSTQgYg"
    val refused = try {
        DidKey.parse(noSuchKey)
        false
    } catch (_: IllegalArgumentException) {
        true
    }
    check(refused)
}
```

**The key behind the name:** `DeviceKey`. Its `id` is the `DidKey`. An app signs with `signApp(context, message)`, and `id.verifyApp(context, message, signature)` checks it — ECDSA on P-256 over SHA-256, as 64 raw `r ‖ s` bytes. The `context` names what the signature is for, so one made for `"chess/move"` is refused for `"chess/resign"`. Do not reach for the raw `sign`: it is `@IdentityInternalApi`, because kuilt's own admission statements are raw signatures, and an app signing bytes a peer handed it could be made to sign one. `signApp` signs under an `app/<context>` prefix no kuilt statement can start with, and refuses a `kuilt` or `kuilt/…` context. `DeviceKey` is an interface with no accessor for the private half, so a key a hardware or browser store will not hand out still fits. `DeviceKey.generate()` makes one in memory, which is gone with the process: do not hand-roll keeping it, since keeping it is `DeviceKeyStore`'s job.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceKeySigns -->
```kotlin
internal suspend fun sampleDeviceKeySigns() {
    // This device's key. A real app gets it from a key store, so it is the same key tomorrow.
    val key = DeviceKey.generate()

    // The app signs its own bytes under a context naming what they are for; anyone holding only the
    // device's public name can check the signature.
    val move = "move 12: e4".encodeToByteArray()
    val signature = key.signApp("chess/move", move)
    check(key.id.verifyApp("chess/move", move, signature))

    // A signature proves this key, this context and this message, nothing else.
    val someoneElse = DeviceKey.generate()
    check(!someoneElse.id.verifyApp("chess/move", move, signature))
    check(!key.id.verifyApp("chess/resign", move, signature))
    check(!key.id.verifyApp("chess/move", "move 12: d4".encodeToByteArray(), signature))

    // "kuilt" is kuilt's own context, so no app signature can pass for one of its statements.
    val refused = try {
        key.signApp("kuilt/admit-proof", move)
        false
    } catch (_: IllegalArgumentException) {
        true
    }
    check(refused)
}
```

**Proving the key to a server, before any room:** `DeviceProof`. Do not hand-roll a signed query parameter, a "sign this challenge" endpoint, or a proof under a `signApp` context of your own for a request that carries only a URL, such as a browser's WebSocket upgrade. A proof under an app context is one any app's own `signApp` call could mint; a `DeviceProof` is a kuilt statement, tagged `kuilt/device-proof`, so it never decodes as a room's admission proof, a challenge or a grant, nor they as it. `DeviceProof.sign(device, audience, resource, nonce)` signs the device's own key, the `audience` (the origin being dialled, `scheme://host[:port]` with `ws` as `http` and `wss` as `https`), the `resource` (the request path, no query) and the server's `nonce`. Take the audience from the URL you dial, never from anything the server sends: a hostile server relaying a real server's nonce then gets a proof made out to itself. `wire` travels in the query, base64url; the server reads it with `DeviceProof.decode`, `null` on anything malformed, and `isSignedBySubject()` checks the signature under the `subject` it names and no other key. That proves the device holds the key, and nothing more: whether the server knows that key is a pass's question (`GrantTrust`, below). Fetch a fresh nonce for every dial; checking that a nonce is the server's own and spending it once is not this statement's job. On the client, [`DeviceProofDialer`](fabrics.md#proving-the-devices-key-on-every-dial) fetches, signs and puts both in the query on every dial, as a loom's `weft`.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceProof -->
```kotlin
internal suspend fun sampleDeviceProof() {
    // The device, about to dial wss://boards.example/board. It fetched a fresh nonce from the server first.
    val device = DeviceKey.generate()
    val nonce = "a nonce the server served".encodeToByteArray()

    // The audience comes from the URL being dialled, wss mapped to https, never from the server's answer.
    val proof = DeviceProof.sign(device, audience = "https://boards.example", resource = "/board", nonce = nonce)
    val sent: ByteArray = proof.wire // base64url, in the query

    // The server reads it back, and checks the origin and path it answers on, and its own nonce.
    val received = checkNotNull(DeviceProof.decode(sent))
    check(received.audience == "https://boards.example" && received.resource == "/board")
    check(received.nonce.contentEquals(nonce))

    // It proves the device holds the key it names, and nothing more: whether the server knows that
    // key is a pass's question.
    check(received.subject == device.id && received.isSignedBySubject())

    // Change one byte of the signature, and it no longer proves the key.
    val edited = sent.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
    check(DeviceProof.decode(edited)?.isSignedBySubject() == false)
}
```

**The server's nonces, spent once:** `ProofNonces`. Do not hand-roll a table of issued nonces, a timestamp nonce with no record of spends, or a "seen" set with no bound. A table of issued nonces is state an anonymous flood fills for free. `ProofNonces.create()` makes one per server process, with a 32-byte secret from the platform's CSPRNG that never leaves it. `issue()` returns a 41-byte nonce that carries its own time and a MAC under that secret, so the server keeps no record of handing it out. `check(nonce)` answers `NonceCheck.Unknown` for one this instance did not issue (another process's, one from before a restart), `Expired` once its 60 s are up, or `Fresh`. Only a `Fresh` can be spent. `spend(fresh)` answers `Spent` once and `Replayed` for every spend after, from any thread. Spend only after the proof's signature checks out, so someone who saw the nonce in flight cannot burn it with a bad signature. The spent set holds at most 65 536 live entries; a full set answers `Overloaded` (back off) rather than forget a live one, and frees each slot as its nonce runs out. The instance keeps its own time on a monotonic `TimeSource`, read through a high-water mark so even a source that steps back never reads earlier than before, so no clock step, back, or forward and back again, lets a spent nonce in twice. It also reads the wall `Clock`, and when the two disagree by more than the ttl (a clock change, or a sleep the time source did not count) it draws a new secret: every outstanding nonce is then `Unknown`, and a `Fresh` checked before is `Expired` at its spend. In a test, pass `timeSource` and `clock` to `create` and move them together, unless the step is what you are testing. One process is the scope: behind a load balancer, route the nonce fetch and the dial to the same instance.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleProofNonces -->
```kotlin
internal suspend fun sampleProofNonces() {
    // One per server process, made at start-up. Its secret never leaves it, and it keeps its own time.
    val nonces = ProofNonces.create() // 60 s each, at most 65 536 spent ones kept

    // A device asks for a nonce, and the server keeps no record of handing it out.
    val served = nonces.issue()

    // The device dials with a proof over it. The server checks the nonce is its own and fresh…
    val fresh = nonces.check(served)
    check(fresh is NonceCheck.Fresh)
    // …checks the proof's signature (not shown), and only then spends the nonce.
    check(nonces.spend(fresh) == NonceSpend.Spent)

    // The same proof again is a replay, whoever sends it. A minute on, it is Expired instead,
    // and if the wall clock and the server's own time come to disagree by more than the ttl, the
    // server draws a new secret, so it is Unknown: either way the device fetches another.
    val again = nonces.check(served)
    check(again is NonceCheck.Fresh && nonces.spend(again) == NonceSpend.Replayed)
}
```

**The server's check, in one call:** `DeviceProofGate`. Do not hand-roll the sequence of `DeviceProof.decode`, an origin check, `ProofNonces.check`, `isSignedBySubject`, `spend` and `GrantTrust.verify`: the order is the security. Build one gate per server from its own `DeviceKeyStore` (never a bare host key: the store's key is the one issuer it trusts), the `RevocationList` and `PersonaCache` its rooms use (`PersonaCache.inMemory(bound)` or `PersonaCache.open(store, bound)`), the origins it answers on as `https://host[:port]` (configured, never read from `Host`), the `ProofNonces` its nonce route issues from, and the `roomId` a `GrantScope.Room` pass must name. `verify(proof, pass, resource, now)` takes the proof's wire bytes, the decoded pass or `null`, the request path, and the wall clock in epoch ms, which only the pass check reads. It answers the first failure, in order: `Malformed`, `WrongAudience`, `UnknownNonce`, `ExpiredNonce`, `BadSignature`, then the spend's `Replayed`, `ExpiredNonce` or `Overloaded`. Nothing before the signature touches the spent set, so a garbage signature from someone who saw the nonce cannot burn it. A good proof is `DeviceProofVerdict.Proven(key, pass, claimed)`, with `pass` the `GrantVerdict` for the key, or `null` when none came, and `claimed` the persona the proof names, unjudged (below). **Proven is not known:** a revoked, expired, foreign or absent pass still proves the key, and only `pass == GrantVerdict.Valid` means the server knows the device; treat the rest as newcomers. Only the gate can build a `Proven`. In a test, build the gate on `fakeKeyStore` (`:kuilt-identity-test`) and the nonces on the test scheduler's `timeSource`, and it runs on virtual time on wasmJs too.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceProofGate -->
```kotlin
internal suspend fun sampleDeviceProofGate() {
    // The server, made once at start-up: its own key store, its rooms' revocations and persona
    // graphs, the origins it answers on, the nonces its nonce route serves, and the room a pass must
    // cover here.
    val server = InMemoryDeviceKeyStore() // a real server keeps its key with DeviceKeyStore.platform
    val personas = PersonaCache.inMemory(bound = 500) // PersonaCache.open on a real server
    val nonces = ProofNonces.create()
    val gate = DeviceProofGate(server, RevocationList.inMemory(), personas, setOf("https://boards.example"), nonces, roomId = "board-1")
    val now = 1_700_000_000_000L // epoch ms, from your clock: read only to check a pass

    // A device the server let in once, holding the pass it was given.
    val device = DeviceKey.generate()
    val pass = Grant.issue(server.deviceKey(), device.id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = Grant.NO_EXPIRY)

    // It fetches a nonce, signs a proof for the URL it dials, and dials with both in the query.
    val proof = DeviceProof.sign(device, audience = "https://boards.example", resource = "/board", nonce = nonces.issue())
    val verdict = gate.verify(proof.wire, pass, resource = "/board", now = now)
    check(verdict is DeviceProofVerdict.Proven && verdict.key == device.id)
    check(verdict.pass == GrantVerdict.Valid) // only Valid means the server knows the device

    // The same proof again is a replay: a device fetches a fresh nonce for every dial.
    check(gate.verify(proof.wire, pass, resource = "/board", now = now) == DeviceProofVerdict.Replayed)

    // A device with no pass still proves its key, and is a newcomer: the app decides.
    val stranger = DeviceKey.generate()
    val knock = DeviceProof.sign(stranger, audience = "https://boards.example", resource = "/board", nonce = nonces.issue())
    val unknown = gate.verify(knock.wire, pass = null, resource = "/board", now = now)
    check(unknown is DeviceProofVerdict.Proven && unknown.pass == null)
}
```

**Proving a persona to a server, before any room:** `DeviceProof.sign(key, audience, resource, nonce, persona)` and `DeviceProofGate(store, revocations, personas, audiences, nonces, roomId)`. Do not put a persona id in the query beside a device proof, and do not trust the id a device names: an endorsement carries no signature from the key it endorses, so anyone can make a persona that lists a stranger's key. The five-argument `sign` writes a version 2 proof that signs the persona with the subject, audience, path and nonce, so nobody on the way can move it into another persona (the four-argument `sign` writes version 2 naming no persona, the device itself; since protocol 17 no build reads version 1). The URL carries the proof and the pass alone, about 800 of a request line's 4,096 bytes; the persona's graph goes in the first frame after the upgrade, or comes from the server's cache. Judging takes two steps, because the graph arrives after the nonce is spent. At the upgrade, `verify` proves the key, spends the nonce and records the persona as `Proven.claimed`, unjudged. When the first frame arrives, `judgePersona(proven, presented, now)` merges `presented` over the cache's graph of that persona and answers `PersonaVerdict.Proven` only when the graph holds the key `isValid` now, never `hasAuthorityAsDevice`. Otherwise it answers `Unproven(key, claimed)`, a refusal, distinct from a device that dialled as itself (`claimed == null`). A revocation in the cache counts whether or not the device presents it. Statements past `DeviceProofGate.MAX_PRESENTED_BYTES` (256 KiB) are `TooLarge`, refused unread. A statement carrying more than one signature is `Unproven` before any signature is checked, as a room refuses it: send what a `PersonaGraph` holds, which carries one each. The gate never writes the cache: once the app admits the device, it merges the statements itself, and later dials present nothing. A pass to a persona is judged in `PersonaVerdict.Proven.pass`, against the cache alone, so it is good only for a persona the server holds.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DeviceProofSamples.kt#samplePersonaDeviceProofGate -->
```kotlin
internal suspend fun samplePersonaDeviceProofGate(server: DeviceKeyStore, phone: DeviceKeyStore, secureRandom: Random) {
    // The server's gate reads the persona graphs its rooms keep, and never writes them.
    val personas = PersonaCache.inMemory(bound = 500) // PersonaCache.open on a real server
    val nonces = ProofNonces.create()
    val gate = DeviceProofGate(server, RevocationList.inMemory(), personas, setOf("https://boards.example"), nonces, roomId = "board-1")
    val now = 1_700_000_000_000L

    val key = phone.newPersonaKey()
    val graph = incept(key, recovery = emptyList(), random = secureRandom)

    // First dial. At the upgrade the gate proves the key and spends the nonce; the persona the
    // proof claims is recorded, not yet judged.
    val first = DeviceProof.sign(key, audience = "https://boards.example", resource = "/board", nonce = nonces.issue(), persona = graph.persona)
    val upgraded = gate.verify(first.wire, pass = null, resource = "/board", now = now)
    check(upgraded is DeviceProofVerdict.Proven && upgraded.claimed == graph.persona)

    // The server knows nothing of the persona, so the phone sends its graph in the first frame, and
    // the gate judges the claim against it. A claim the graph does not back is Unproven: a refusal.
    val judged = gate.judgePersona(upgraded, presented = graph.statements, now = now)
    check(judged is PersonaVerdict.Proven && judged.persona == graph.persona)

    // The app admits it, and caches the persona: that is the app's call, never the gate's.
    personas.merge(graph.persona, graph.statements, presenterAdmitted = true, now = now)

    // Later dials present nothing, and the cache decides, revocations it heard included.
    val later = DeviceProof.sign(key, audience = "https://boards.example", resource = "/board", nonce = nonces.issue(), persona = graph.persona)
    val again = gate.verify(later.wire, pass = null, resource = "/board", now = now)
    check(again is DeviceProofVerdict.Proven && gate.judgePersona(again, presented = emptyList(), now = now) is PersonaVerdict.Proven)
}
```

**A pass to come back:** `Grant`. Do not hand-roll a "remember this device" cookie or a signed blob that lets an *already-admitted* device back in. A grant is not an invite: it names the key of a device the host has already let in once, so a newcomer has nothing to put in it. `Grant.issue(host, subject, scope, issuedAt, notAfter)` is the host's signed statement that the device with key `subject` may return to `GrantScope.Room(roomId)`, or to `GrantScope.AnyRoomOfIssuer`, until `notAfter` (`Grant.NO_EXPIRY` for never). Times are epoch milliseconds you pass in; a grant never reads a clock. `wire` is what the device keeps and presents, and `Grant.decode(wire)` reads it back, `null` on anything malformed. A grant is not a secret, since it is useless without the subject's key. `isSignedByIssuer` checks the signature and nothing else: whether the issuer, subject, room and expiry are right for this room now is `GrantTrust`'s job, below.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleIssueGrant -->
```kotlin
internal suspend fun sampleIssueGrant() {
    val host = DeviceKey.generate() // the host's own key
    val phone = DeviceKey.generate() // the device being let in
    val now = 1_700_000_000_000L // epoch ms, from your clock: a grant never reads one

    // On admitting the phone, the host signs it a pass back into this room for the next hour.
    val grant = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = now, notAfter = now + 3_600_000)
    val kept: ByteArray = grant.wire // what the phone stores, and presents when it returns

    // When the phone comes back, the host reads the pass and checks it signed exactly these terms.
    val presented = checkNotNull(Grant.decode(kept))
    check(presented.isSignedByIssuer() && presented.issuer == GrantAuthority.Key(host.id))
    check(presented.subject == GrantSubject.Key(phone.id) && presented.scope == GrantScope.Room("table-7"))
    check(now + 60_000 < presented.notAfter) // a minute later, still good

    // Damage it — here the last byte of the signature — and it is no longer the host's pass.
    val edited = kept.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
    check(Grant.decode(edited)?.isSignedByIssuer() == false)
}
```

**A pass for a person, not a device:** `GrantSubject.Persona`. Do not keep a list of a person's device keys beside each pass, or issue one pass per device. `Grant.issue(key, authority, subject, scope, issuedAt, notAfter)` names who issued it, a `GrantAuthority`, and who it lets back in, a `GrantSubject`. The authority is `GrantAuthority.Key(key.id)` for a host acting as itself, or `GrantAuthority.Persona(persona, key.id)` for a host acting as its persona, and `key` must be the authority's signer. The subject is `GrantSubject.Key(deviceKey)` or `GrantSubject.Persona(persona)`. The five-argument `issue` above is the key-to-key case. `issue` writes a key-to-key pass as version 1, which a build from before personas still reads, and a pass naming a persona as version 2; `decode` reads both. `GrantTrust` checks both kinds: see *Is a persona's pass good here*, below. A room does all of this for you: hosting under `ActAs.Persona`, it issues each joiner a pass in its persona's name, to the joiner's persona when the joiner was admitted as one, and keeps a departed member's seat under that persona, so any valid device of it comes back on the pass. Issue one by hand only outside a room.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleIssuePersonaGrant -->
```kotlin
internal suspend fun sampleIssuePersonaGrant() {
    // The host hosts as its persona, from one of that persona's devices.
    val hostDevice = DeviceKey.generate()
    val sealing = PersonaSealingKey(DeviceKey.generate().id.compressedPoint())
    val hostPersona = Inception.create(hostDevice.asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
    // The person being let in, named by persona rather than by the device they came in on.
    val guest = Inception.create(DeviceKey.generate().asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
    val now = 1_700_000_000_000L

    // A pass from the host's persona, signed by this device, to every device of the guest's persona.
    val pass = Grant.issue(
        hostDevice,
        GrantAuthority.Persona(hostPersona, signer = hostDevice.id),
        GrantSubject.Persona(guest),
        GrantScope.AnyRoomOfIssuer,
        issuedAt = now,
        notAfter = Grant.NO_EXPIRY, // cut off through a revocation rather than run out
    )
    val presented = checkNotNull(Grant.decode(pass.wire))
    check(presented.issuer == GrantAuthority.Persona(hostPersona, hostDevice.id) && presented.isSignedByIssuer())
    check(presented.subject == GrantSubject.Persona(guest))
}
```

**An agent acting for a person:** `Delegation`, `DelegatedScope` and `DelegationTrust`. Someone shows you bytes saying their AI assistant acts for a person, and you are reaching for a signed token of your own, or a "this bot belongs to" column in your app's records. A delegation is a person persona's signed word that an agent persona acts for it, holding the `DelegatedScope`s it may use. Scopes are app-named strings such as `board:write`: kuilt compares them and never reads them, and an app cannot mint one starting `kuilt/`. `Delegation.decode(wire)` reads one and answers `null` for a pass or anything malformed, and `Grant.decode` refuses a delegation the same way, so neither stands in for the other. `issuer` is the person, with the key that signed; `subject` is the agent. `isSignedByIssuer()` checks the signature alone: it does not check that the signing key is still valid for the person, or that the delegation has not been revoked or run out.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#sampleReadDelegation -->
```kotlin
internal suspend fun sampleReadDelegation(wire: ByteArray, person: PersonaId): Boolean {
    // The bytes an agent showed you as its authority. A pass, or anything else, decodes to null.
    val delegation = Delegation.decode(wire) ?: return false
    // Signed by its issuer's key over exactly these terms. This checks the signature alone: whether that
    // key is still valid for the person, and whether the delegation was revoked or has run out, it does not.
    if (!delegation.isSignedByIssuer()) return false
    // Whose agent it is, and whether it holds the scope this action needs. kuilt compares scopes; the app
    // decides what each one allows.
    return delegation.issuer.persona == person && DelegatedScope("board:write") in delegation.scopes
}
```

To sign one, the person's device calls `PersonaStore.delegate(by, request) { approver }`, and nothing else signs a delegation. The agent's `DelegationRequest` names the person, its own persona, the scopes it asks for and until when, and a `RequestOrigin`: what the channel that carried it saw. The `DelegationApprover`, the trailing lambda, is a required parameter, and no agent gets its first delegation without it: the app shows the person the request, and answers a `DelegationAnswer` (those scopes or fewer, that expiry or sooner) or `null` for no. Do not write an approver that says yes on its own unless the app means to offer that. `DelegationOutcome` is `Delegated` (hand `delegation.wire` to the agent), `Declined` (the person said no) or `Refused` (kuilt would not sign it). Only short delegations are signed: a `notAfter` more than `Delegation.MAX_UNHEARD_LIFETIME_MILLIS` (seven days) after now, `Grant.NO_EXPIRY` included, is `Refused` before the approver is asked. The store keeps what it signed, with the persona, and `delegations(persona)` lists them. Delegate to one agent persona from one person persona only: an agent holding delegations from two of a person's personas links them.

**Renewing is the same call, and it is silent.** Do not keep a list of approved agents of your own. An agent asking for no more than the person last gave it is signed for without the approver, and `Delegated.renewed` is `true`. "No more" is no new scope, and no longer a period from now to `notAfter` than the last delegation had from `issuedAt` to `notAfter`. So the agent asks for `held.notAfter - held.issuedAt` from now, or less, near the end of the one it holds. Anything more asks the person, and so does a request after `revokeAgent`, or one more than five minutes after the last delegation ran out. Tell the person, where they say yes, that the yes lasts until they revoke the agent.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#sampleDelegate -->
```kotlin
internal suspend fun sampleDelegate(personas: PersonaStore, me: StoredPersona, request: DelegationRequest, askThePerson: suspend (String) -> Boolean): ByteArray? {
    // The trailing lambda is the approver, the hook: an agent gets nothing until it says yes. This one asks
    // the person and grants what was asked. An approver may grant fewer scopes or a shorter time, never more.
    // Its yes lasts: the agent is renewed without asking while it wants no more, until personas.revokeAgent.
    val outcome = personas.delegate(me.key, request) { asked ->
        val question = "${asked.origin.description} asks to act for you with ${asked.scopes.map { it.value }}"
        if (askThePerson(question)) DelegationAnswer(asked.scopes, asked.notAfter) else null
    }
    return when (outcome) {
        // Signed by this device's key for the person, and kept in the store. The agent gets the bytes.
        // outcome.renewed says whether the person was asked.
        is DelegationOutcome.Delegated -> outcome.delegation.wire
        // The person said no.
        DelegationOutcome.Declined -> null
        // kuilt would not sign it: one living past Delegation.MAX_UNHEARD_LIFETIME_MILLIS, say.
        is DelegationOutcome.Refused -> null
    }
}
```

To accept one, a verifier (a server shown an agent's token, say) calls `DelegationTrust(cache).verify(delegation, presenter, personStatements, agentStatements, scopes, now)`, never `isSignedByIssuer()` alone. `presenter` is a `GrantPresenter.PersonaKey` of the key the agent *proved* in this exchange, as the agent persona; the two statement lists are the ones that came beside the delegation; `scopes` is what this action needs, and is required. Each persona is judged as a room host judges a joiner: the cache's graph of it, or the presented inception when the cache holds none, with the presented statements merged on top. So a first presentation to a verifier that never met either persona works, and a revocation the cache already holds counts even when the agent leaves it out. `DelegationVerdict` is `Valid` (the person, the agent, every delegated scope) or the first thing wrong, in this order: `TooLarge` (either persona's statements past `DeviceProofGate.MAX_PRESENTED_BYTES`, 256 KiB each, or a copy carrying more than one signature, refused before any signature is checked), `Redelegated` (a parent: one hop only), `Retired`, `SignerNotValid` (the signing device was revoked or never endorsed), `BadSignature`, `WrongSubject` (the presenter is not the agent), `Revoked` (issued before the cutoff the verifier heard from the person for this agent, below), `Unrevocable` (it lives past `Delegation.MAX_UNHEARD_LIFETIME_MILLIS` and the verifier has not heard the person, below), `NotYetValid` (dated past `GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS`), `Expired`, `NotDelegated` (a scope asked for is not delegated). It reads no clock and writes nothing, so after a `Valid` the app acts on, pin the person with `cache.recordDelegationFrom(person, delegation.notAfter, now)`: news about it merged later (`merge(presenterAdmitted = false)`) is then kept while the delegation can come back. Each pin also drops the pins that have run out at `now`. Pin only the delegations you act on, not every one you check: anyone can mint a person and an agent that come back `Valid`.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#sampleDelegationTrust -->
```kotlin
internal suspend fun sampleDelegationTrust(
    personas: PersonaCache,
    delegationWire: ByteArray,
    personWires: List<ByteArray>,
    agentWires: List<ByteArray>,
    agentKey: DidKey,
    now: Long,
): PersonaId? {
    // A token from an agent: the delegation, and beside it each persona's statements. agentKey is the key
    // the agent proved in this exchange (a DeviceProofGate's Proven.key, say), never one it only named.
    val delegation = Delegation.decode(delegationWire) ?: return null
    val personStatements = personWires.mapNotNull(PersonaStatement::decode)
    val agentStatements = agentWires.mapNotNull(PersonaStatement::decode)
    val presenter = GrantPresenter.PersonaKey(agentKey, delegation.subject.persona)
    // The scopes this action needs are required: kuilt checks they were delegated; the app says what they allow.
    val verdict = DelegationTrust(personas).verify(delegation, presenter, personStatements, agentStatements, setOf(DelegatedScope("board:write")), now)
    if (verdict !is DelegationVerdict.Valid) return null
    // Judging cached nothing. Pin the person, so news of a revoked device or a retirement is kept while
    // this delegation may come back.
    personas.recordDelegationFrom(verdict.person, delegation.notAfter, now)
    return verdict.person
}
```

To revoke an agent, the person's device calls `PersonaStore.revokeAgent(person, agent)`: every delegation the person gave that agent before the cutoff it returns is void, and one given at or after it is not. The cutoff is a millisecond past now and past the latest delegation the store gave the agent, it only moves later, and the store keeps it with the persona (`agentCutoffs(person)` reads them). kuilt tells no one. `publishRevocations(person, by)` signs the whole list, a `PublishedRevocations` (`kuilt/revocations` v1), and the app carries its `wire` to every server the agent acts on, after each revocation and whenever it likes. The list leaves out an agent's cutoff once every delegation it voids has run out, which keeps it under `PublishedRevocations.MAX_BYTES` (16 KiB, about 377 agents); past that, it throws rather than sign a list no verifier would merge.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#samplePublishRevocations -->
```kotlin
internal suspend fun samplePublishRevocations(personas: PersonaStore, me: StoredPersona, agent: PersonaId): ByteArray {
    // Every delegation this person gave the agent before now is void wherever this list is heard. The
    // cutoff is kept with the persona on this device, and only moves later.
    personas.revokeAgent(me.id, agent)
    // The whole list, signed by this device's key for the person. kuilt sends it nowhere: carry the bytes
    // to every server the agent acts on, after each revocation and whenever you like.
    return personas.publishRevocations(me.id, me.key).wire
}
```

A verifier takes the list with `cache.hear(wire, carrier, personStatements)`, which answers a `HearOutcome`. Every cutoff in it counts from then on, whoever carried it: a delegation issued before its agent's cutoff is `Revoked`. `carrier` is who showed you the list, as a `GrantPresenter.PersonaKey` of a key it *proved* in this exchange, or `null`. Only the person's own key, presenting as the person, makes the person **heard** (`Heard`). The agent's copy of the same list still merges (`Merged`), but hears no one, or an agent could carry an old empty list around and look revocable. What is heard lives beside the person's entry in the cache: let the person's device in first (`merge(presenterAdmitted = true)`), or the list is dropped (`NotCached`). A list past `PublishedRevocations.MAX_BYTES` merges nothing (`TooLarge`), and so does one whose signer is not valid for the person. One this build cannot read, a later version included, from the person's own signer, leaves the person not heard (`Unreadable`). A verifier holds at most 377 cutoffs for one person, one list's worth: a list that would take it past that merges nothing and leaves the person not heard (`CutoffsFull`), and every cutoff held stays.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#sampleHearRevocations -->
```kotlin
internal suspend fun sampleHearRevocations(personas: PersonaCache, listWire: ByteArray, personKey: DidKey, personWires: List<ByteArray>, now: Long): Boolean {
    // The person's own page sent its list over a channel on which it proved personKey (a DeviceProofGate's
    // Proven.key, say), never a key it only named.
    val person = PublishedRevocations.decode(listWire)?.issuer?.persona ?: return false
    val personStatements = personWires.mapNotNull(PersonaStatement::decode)
    // What is heard lives beside the person's entry, so let the person's device in first, as at sign-in.
    personas.merge(person, personStatements, presenterAdmitted = true, now = now)
    // Carried by the person's own key, the list makes the person heard: its long-lived delegations count
    // here from now on, and a revoked one is refused. An agent's copy still merges, but hears no one.
    return personas.hear(listWire, GrantPresenter.PersonaKey(personKey, person), personStatements) == HearOutcome.Heard
}
```

A delegation that lives until the person revokes it comes only from `PersonaStore.delegateUntilRevoked(by, request) { approver }`, still through the approver; `delegate` refuses one past the ceiling. Both refuse to sign for an agent before its cutoff, so asking again in the millisecond you revoked it is `Refused`: ask again from the cutoff. A request's `notAfter` of `Grant.NO_EXPIRY` asks for no expiry at all. It counts only where the person was heard, and is `Unrevocable` everywhere else, so carry the person's list to each server before the agent needs it there.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#sampleDelegateUntilRevoked -->
```kotlin
internal suspend fun sampleDelegateUntilRevoked(personas: PersonaStore, me: StoredPersona, agent: PersonaId, origin: RequestOrigin): ByteArray? {
    // A delegation with no expiry, for an agent the person means to keep: the only call that signs one, and
    // still only through the approver. It counts only where the person has been heard (sampleHearRevocations).
    val request = DelegationRequest(me.id, agent, setOf(DelegatedScope("board:write")), Grant.NO_EXPIRY, origin)
    val outcome = personas.delegateUntilRevoked(me.key, request) { asked -> DelegationAnswer(asked.scopes, asked.notAfter) }
    return (outcome as? DelegationOutcome.Delegated)?.delegation?.wire
}
```

**An agent with no machine of its own, held by your server:** a second `PersonaStore`. Someone's assistant reaches your server over HTTP with nowhere to keep a key, and you are reaching for a row in your users table, or for minting it beside the server's own personas. The server mints the agent's persona (`mint`) at the person's request, in a persona store over a `DeviceKeyStore` *of the agents' own*, opened under its own name, and with its own store key. A separate store key alone is not enough. Two persona stores over one key store take each other's personas when they open, and `forgetPersonas` in either erases the other's keys.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#sampleHoldAgents -->
```kotlin
internal suspend fun sampleHoldAgents(store: DurableStore, agentKeys: DeviceKeyStore): PersonaStore {
    // A server holding personas for agents that have no machine of their own. agentKeys is a key store for
    // agents alone, under its own name: DeviceKeyStore.platform("board-agents", directory), say, beside
    // the server's own "board". Two persona stores over one key store take each other's personas when they
    // open, and forgetPersonas in either erases the other's keys. The store key is the agents' own too.
    return PersonaStore.open(store, agentKeys, StoreKey("board.agents"))
}
```

The server sends the new persona's id to the person's page, which delegates to it like any other agent, through `delegate` or `delegateUntilRevoked`. Say in the `RequestOrigin` which server holds the agent, because the person is trusting that server: it can act as the agent, within the scopes granted. It holds no key of the person's, so it can neither widen those scopes nor act as the person. Mint one agent per person persona. An agent delegated to by two of someone's personas links the two for anyone shown both delegations.

The page sends back the delegation and the person's statements. The `PersonaStore` keeps neither, so keep both with the agent. The agent signs in with your app's own token, and the server checks the delegation at each action:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/DelegationSamples.kt#sampleHeldAgentMayWrite -->
```kotlin
internal suspend fun sampleHeldAgentMayWrite(
    agents: PersonaStore,
    people: PersonaCache,
    agent: PersonaId,
    delegationWire: ByteArray,
    personWires: List<ByteArray>,
    now: Long,
): Boolean {
    // The agent signed in with the app's own token, which told the server which held persona it is. The
    // server has that persona's key, so it is the one presenting it. One it has forgotten can do nothing.
    val held = agents.personas().find { it.id == agent } ?: return false
    val agentStatements = agents.graph(agent)?.statements ?: return false
    // What the person's page sent when it delegated: the app keeps both with the agent.
    val delegation = Delegation.decode(delegationWire) ?: return false
    val personStatements = personWires.mapNotNull(PersonaStatement::decode)
    // Asked at each action, never remembered, so a revocation the server has heard stops the next one.
    val presenter = GrantPresenter.PersonaKey(held.key.id, held.id)
    val verdict = DelegationTrust(people).verify(delegation, presenter, personStatements, agentStatements, setOf(DelegatedScope("board:write")), now)
    if (verdict !is DelegationVerdict.Valid) return false
    people.recordDelegationFrom(verdict.person, delegation.notAfter, now)
    return true
}
```

The person ends it with `revokeAgent` and the published list, as above. The server still holds the agent's key then, and it is of no use. When the server is done with the agent, `agents.forget(agent)` erases the key. To take a held agent into a room, give its room factory the agents' key store as `deviceKeyStore`, so that the agent's passes are kept there and go when it is forgotten.

**An agent in a room, seen as its person's:** `ActAs.Persona(stored, personas, actingFor)`. You want a room to show "Ana's assistant", and you are reaching for a delegation in an app message after the join, or a second check in your own code. Give the agent's room a `DelegationSource`, which answers a `PresentedDelegation`: the delegation and the person's statements that came with it. `ActAs.Ephemeral(persona, actingFor)` takes one too. The room asks the source at the join and at every reconnect, and shows the host both beside its proof.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleJoinActingForAPerson -->
```kotlin
public suspend fun sampleJoinActingForAPerson(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    agent: StoredPersona,
    personas: PersonaStore,
    delegationFromAna: suspend () -> PresentedDelegation?,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        // Asked at the join and at every reconnect, so a renewed delegation is shown at the next one.
        actAs = { ActAs.Persona(agent, personas, actingFor = DelegationSource { delegationFromAna() }) },
        deviceId = { "assistant" },
    )
    return factory.join(tag, memberName = "Ana's assistant")
}
```

The host checks it with `DelegationTrust` before its policy answers. `AdmissionRequest.delegation` is the `Valid` verdict, with the person and the scopes, and `Member.actingFor` names the person on every member's roster. The other members have the host's word for it, which the host signs, and never see the delegation. A delegation that does not hold refuses nobody. The agent joins as a plain persona, `delegation` is `null`, and the host logs the verdict (`room.delegation.not-good`), so a policy that requires one checks for it.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleAdmitAgentsOf -->
```kotlin
public fun sampleAdmitAgentsOf(people: Set<PersonaId>, notAnAgent: RejectCode): AdmissionPolicy = AdmissionPolicy { request ->
    // The host has checked the delegation: null means none held, whatever the joiner showed.
    // Asked again when an agent comes back without the one it was let in on, so a revoked agent stops here.
    val delegation = request.delegation
    if (delegation != null && delegation.person in people && DelegatedScope("board:write") in delegation.scopes) {
        AdmissionDecision.Admit(GrantTerms(readmitFor = 1.hours))
    } else {
        AdmissionDecision.Reject(notAnAgent)
    }
}
```

A person revokes with `PersonaStore.revokeAgent`, and nothing else is needed to tell a room host: a room acting as a persona that has delegated shows the host its published list at each join, and the host hears it. A revocation removes nobody from the room. It counts when the agent next knocks. An agent let in on a delegation gets its held seat back, or comes back on its pass, only beside a good delegation from the same person for the same scopes. Otherwise the seat is given up and the policy is asked again, as at a first join, so the policy above turns a revoked agent away. The pass itself says which delegation it was given on (`Grant.basis`), so a restarted host does the same.

**Is this pass good here, now:** `GrantTrust`. Do not hand-roll the checks on a presented grant, or a second list of voided passes beside them. `GrantTrust(hostKey, revocations).verify(grant, subject, roomId, now)` answers `GrantVerdict.Valid` or the first thing wrong, always in this order: `UntrustedIssuer` (not this host's key — the only issuer a host trusts, so a pass from before a host change lands here), `BadSignature`, `WrongSubject` (the grant names another key than the one the presenter *proved* it holds — pass the proven key, never a claimed one), `WrongScope` (a `Room` pass for another room; `AnyRoomOfIssuer` is good in every room the host runs), `Revoked`, `NotYetValid` (`issuedAt` more than `GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS`, five minutes, past `now`: issued while the host's clock ran ahead), `Expired` (`now >= notAfter`; a `Grant.NO_EXPIRY` pass never expires), `DelegationNotShown` (given to an agent on its person's delegation, `Grant.basis`, and you passed no matching `GrantBasis(valid)` as `basis`). It reads no clock, and never throws on a bad grant. To void the passes a device holds, `RevocationList.revoke(subject, notBefore)`: every grant issued to that key before the cutoff is `Revoked`, and one issued at or after it works. **Pick a cutoff later than every grant you mean to stop, not the clock now:** a grant issued in the same millisecond has `issuedAt == notBefore` and stays good, which under virtual time is the usual case. Use `now + 1`, or the later of that and the latest `issuedAt` you gave the device plus one, which also catches a grant issued while the clock ran ahead and was then set back. With only the clock, such a pass is `NotYetValid` until its date comes within the allowance, and from then on it works again. A `NotYetValid` pass sends the device through ordinary admission, which the policy may refuse. The fresh pass on that admission's `Welcome` then replaces the bad one: the room keeps it with `DeviceKeyStore.keepFreshGrant`, which gives up a held grant dated beyond the allowance past it. A renewal never does, so a replayed or late copy cannot displace the pass held. Revoking stops a return on an old pass, and is not a ban: a revoked device that knocks again is a newcomer, which the admission policy decides (below). It does not remove a device that is in the room now. One cutoff per subject, and `revoke` keeps the later one, so a replayed or reordered call cannot move it earlier. `revoke(GrantSubject.Persona(id), notBefore)` records a persona's cutoff; a key and a persona have separate cutoffs, and `notBefore(GrantSubject)` reads either. `GrantTrust` reads the cutoff of the pass's subject, a key or a persona, and for a pass to a persona the presenting key's cutoff too. `RevocationList.inMemory()` forgets everything with the process — after a restart a revoked device returns on its old pass, the dangerous direction — while losing the host key is the safe one: every grant becomes `UntrustedIssuer`. A real host keeps them with `RevocationList.open(store)`, below.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleGrantTrust -->
```kotlin
internal suspend fun sampleGrantTrust() {
    val host = DeviceKey.generate() // the host's own key: the only issuer it trusts
    val phone = DeviceKey.generate() // a device the host let in once
    val revocations = RevocationList.inMemory()
    val trust = GrantTrust(host.id, revocations)
    val now = 1_700_000_000_000L // epoch ms, from your clock: the check never reads one

    // The phone comes back with the pass the host gave it, having proved it holds `phone`'s key.
    val pass = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = now, notAfter = now + 3_600_000)
    check(trust.verify(pass, phone.id, "table-7", now + 60_000) == GrantVerdict.Valid)

    // The first thing wrong is the answer: another room, another device, too late.
    check(trust.verify(pass, phone.id, "table-8", now + 60_000) == GrantVerdict.WrongScope)
    check(trust.verify(pass, host.id, "table-7", now + 60_000) == GrantVerdict.WrongSubject)
    check(trust.verify(pass, phone.id, "table-7", now + 3_600_000) == GrantVerdict.Expired)

    // Too early: a pass dated more than five minutes past the clock, issued while it ran ahead.
    val postDated = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = now + 600_000, notAfter = now + 3_600_000)
    check(trust.verify(postDated, phone.id, "table-7", now) == GrantVerdict.NotYetValid)

    // The phone is lost: revoke it. A pass issued exactly at the cutoff stays good, so the cutoff is
    // one past the clock, or one issued in this same millisecond would slip through.
    val lostAt = now + 120_000
    val sameMillisecond = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = lostAt, notAfter = lostAt + 3_600_000)
    revocations.revoke(phone.id, notBefore = lostAt + 1)
    check(trust.verify(pass, phone.id, "table-7", lostAt + 60_000) == GrantVerdict.Revoked)
    check(trust.verify(sameMillisecond, phone.id, "table-7", lostAt + 60_000) == GrantVerdict.Revoked)

    // A fresh pass, issued after the cutoff, works again.
    val fresh = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = lostAt + 120_000, notAfter = lostAt + 3_720_000)
    check(trust.verify(fresh, phone.id, "table-7", lostAt + 180_000) == GrantVerdict.Valid)
}
```

**Is a persona's pass good here:** `GrantHost` and `GrantPresenter`. Do not hand-roll a list of a person's device keys beside each pass, or trust a pass because the device that signed it once spoke for the persona. `GrantTrust(GrantHost.Persona(persona), revocations, cache)` is a host hosting as its persona, with its own `PersonaCache`: it trusts a pass in that persona's name (`GrantAuthority.Persona`) only while `cache.graph(persona)?.isValid(signer)` holds at the check, so a sibling revoked since, a retired persona and a persona the cache has never heard of are all `UntrustedIssuer`. The cache must hold the host's own persona. `verify(grant, presenter, roomId, now)` takes a `GrantPresenter`: `Key(key)` for a device presenting as itself, or `PersonaKey(key, persona)` for one presenting as a persona. A presenter carries no graph: the trust reads its own cache at every check, so a revocation that reached the host after the `Hello` still counts. A pass to a persona (`GrantSubject.Persona`) is `Valid` only for a `PersonaKey` presenting as that persona whose key the cache holds valid now; as a bare `Key`, as another persona, from a revoked device, or from a retired persona, it is `WrongSubject`. It is also `Revoked` when the presenter's own key was revoked before it was issued, so revoking one of a guest's devices stops that device returning on the guest's persona pass (failing closed, pending a ruling). A host hosting as its key is `GrantHost.Key(key)`, with its cache, and trusts a pass it issued to a persona on the same terms. The `GrantTrust(hostKey, revocations)` and `verify(grant, subject, …)` forms are the two `Key` arms over an empty cache: they trust key passes only. The order of the checks is unchanged, and `NotYetValid`'s five minutes also cover the drift between two of a persona's devices' clocks.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#samplePersonaGrantTrust -->
```kotlin
internal suspend fun samplePersonaGrantTrust() {
    // The host hosts as its persona from this device; the guest comes back from a device of hers.
    val sealing = PersonaSealingKey(DeviceKey.generate().id.compressedPoint())
    val hostDevice = DeviceKey.generate()
    val host = Inception.create(hostDevice.asStatementSigner(), sealing, recoveryKeys = emptyList())
    val guestDevice = DeviceKey.generate()
    val guest = Inception.create(guestDevice.asStatementSigner(), sealing, recoveryKeys = emptyList())
    val now = 1_700_000_000_000L

    // The host's cache holds its own persona and every guest it admitted, and answers who speaks for each.
    val cache = PersonaCache.inMemory(bound = 500)
    cache.merge(host.persona, listOf(host), presenterAdmitted = true, now = now)
    cache.merge(guest.persona, listOf(guest), presenterAdmitted = true, now = now)
    val trust = GrantTrust(GrantHost.Persona(host.persona), RevocationList.inMemory(), cache)

    // A pass in the host's persona's name, to every device of the guest's persona.
    val pass = Grant.issue(
        hostDevice,
        GrantAuthority.Persona(host.persona, hostDevice.id),
        GrantSubject.Persona(guest.persona),
        GrantScope.Room("table-7"),
        issuedAt = now,
        notAfter = Grant.NO_EXPIRY,
    )
    // The guest's device presents as her persona; the cache, read at the check, says whether it speaks for her.
    val asGuest = GrantPresenter.PersonaKey(guestDevice.id, guest.persona)
    check(trust.verify(pass, asGuest, "table-7", now) == GrantVerdict.Valid)

    // The same device presenting as its key alone is not the persona the pass names.
    check(trust.verify(pass, GrantPresenter.Key(guestDevice.id), "table-7", now) == GrantVerdict.WrongSubject)

    // Revoking the persona voids every pass to it issued before the cutoff, on every device of hers.
    trust.revocations.revoke(GrantSubject.Persona(guest.persona), notBefore = now + 1)
    check(trust.verify(pass, asGuest, "table-7", now) == GrantVerdict.Revoked)
}
```

**Revocations that survive a restart:** `RevocationList.open(store, key)`. Do not hand-roll a file of revoked keys beside an in-memory list. `open` reads the list the host last wrote under `key` (`RevocationList.DEFAULT_STORE_KEY` by default) from a `DurableStore` the app supplies, and every `revoke` on it writes the whole list back and returns once the write is committed. Concurrent revokes write one at a time, and a cancelled one still waits for its write to return, so an older list cannot land on a newer one, unless a write that *threw* commits later anyway; only a later revoke whose write commits after it repairs that. The price is that `revoke` is not cancellable while its write runs. If a write throws, `revoke` throws, the cutoff still holds in this process, and calling `revoke` again writes it. Open one list per key per process. Nothing under the key opens an empty list, which is also what a lost store looks like: every revocation is forgotten. Damaged bytes under the key make `open` throw `IllegalStateException` naming the key, rather than start from nothing. A list holding keys alone is stored as builds from before personas wrote it, so the host can roll back to one; its first persona revocation moves it to a layout those builds refuse to open.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDurableRevocations -->
```kotlin
internal suspend fun sampleDurableRevocations() {
    // The host app's store: a file, a directory, IndexedDB. In memory here.
    val store: DurableStore = InMemoryDurableStore()
    val lostPhone = DeviceKey.generate().id
    val now = 1_700_000_000_000L

    // Revoke through a list opened on the store: `revoke` returns once the list is written.
    val revocations = RevocationList.open(store)
    revocations.revoke(lostPhone, notBefore = now + 1) // one past the clock, as for any revocation

    // The host restarts. The list it opens holds the revocation, so the lost phone's old pass stays void.
    val afterRestart = RevocationList.open(store)
    check(afterRestart.notBefore(lostPhone) == now + 1)
}
```

**Who gets in, and for how long:** `AdmissionPolicy` (`us.tractat.kuilt.session.admit`). Do not hand-roll an "is this joiner allowed" callback, an allow-list check, or a per-member expiry map beside the room. A policy answers `AdmissionDecision.Admit(GrantTerms(readmitFor, reach))` — the pass the newcomer gets: a device away up to `readmitFor` after its last contact always gets back in on it, and up to one and a half times it, depending on when it dropped, whether or not the last renewal reached it (a renewal that fails to sign or to send is tried again, closing in on the end of the pass the device was last sent, and one the link lost is honoured from the host's record of the departure, until a host restart or 256 later departures); the pass lasts one and a half times `readmitFor` and is renewed every half of it while the device stays connected (`Duration.INFINITE` for never expiring), in `GrantReach.ThisRoom` or `AnyRoomOfIssuer` — or `AdmissionDecision.Reject(code)`. **The joiner sees the code's `id` and its `retryable`:** your own `RejectCode` arrives as `RejectCode.Unknown(id, retryable)`, so a terminal one stays terminal and a reconnecting device stops saying Hello. It sees newcomers only: a device whose seat is held, or that returns inside its pass, gets back in without asking it, unless the device was revoked since it was admitted. A return on a pass is a new membership, and its `MembershipEvent.Joined` carries a `ReturningMark` naming the id the device last held, on the host and on every member present. A revoked device's seat is released only by a Hello under that seat's own id: at once when the device holds a pass issued at or after the cutoff, and otherwise only once the policy admits it as a newcomer. Under a new id the revoked seat is never released or taken over, and ends when its hold does. **Revoking is not banning:** it voids the passes a key was issued before the cutoff, so a device holding no later one knocks again as a newcomer and the policy decides it like any other. A revocation cannot be undone, so a policy that refuses every revoked key bans it for good. Refuse on the app's own blocked set instead, which it can undo, and keep that set across restarts as you keep the revocations: a forgotten block lets a revoked device back in as a newcomer. To keep a device out from its next return, block it *and* revoke it: blocking alone leaves a held seat or a pass it holds working, and revoking alone only sends it back to this policy. Neither removes a device that is in the room now. Decide on `request.key`, the key the joiner proved; `displayName` is unverified. `request.principal` is the link's transport-attested principal, the value `Member.principal` will carry: gate on it to admit only an authenticated account, and expect `null` on a link nothing authenticated. The room reads it once, when it takes the joiner's Hello. If the id's link is attested as someone else before the room acts on your answer, the room does not ask your policy, or acts on no part of its answer, admit or refusal, and ends that attempt with nothing sent: the joiner gets back in by saying Hello again. It vouches for the link, not the peer id: on a hub `request.principal` is whoever held the joiner's id when the room took its Hello, which can be a link authenticated as someone else: on a mux hub only if the joiner's own link had ended by then (#3790), on a mesh even while it lives (#2387). Until a hub stamps each frame with its link's principal (#3808), bind the key to the principal in the policy if the two must agree. `AdmissionPolicy.open(readmitFor = 1.hours)` admits everyone, and checks its term when built rather than on a joiner's admission. `HostAdmission(policy, revocations, personas)` is what every host entry point takes — `RoomFactory.host(…, admission = …)`, `AdoptRole.Host(admission)`, `ElectionLobby.start(…, admission = …)` — and it takes no host key, since the room checks passes against its own. A second tab of a device already in the room is a newcomer too: it gets a membership of its own. A policy that throws refuses that joiner with the retryable `RejectCode.AdmissionPolicyFailed`; one still deciding when the joiner's challenge runs out is cancelled, and the joiner's own admit deadline ends the attempt.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#hostAdmissionSample -->
```kotlin
public suspend fun hostAdmissionSample(
    friends: Set<DidKey>,
    blocked: StateFlow<Set<DidKey>>,
    store: DurableStore,
): HostAdmission {
    // RejectCode is open. The joiner does not know this code, so it arrives as
    // RejectCode.Unknown("not-welcome", retryable = false), and a reconnecting device stops knocking.
    val notWelcome = object : RejectCode {
        override val id: String = "not-welcome"
        override val retryable: Boolean = false
    }
    // The room checks returning passes against this list. Kept in the store, since a friend's pass
    // never expires: an in-memory list forgets on restart, and the voided passes work again.
    val revocations = RevocationList.open(store)
    val policy = AdmissionPolicy { request ->
        // `key` is the device key the joiner proved it holds. `displayName` is only its say-so.
        when {
            // The app's blocked set, never the revocations: a revocation cannot be taken back, so
            // refusing every revoked key here would ban it for good.
            request.key in blocked.value -> AdmissionDecision.Reject(notWelcome)
            request.key in friends -> AdmissionDecision.Admit(GrantTerms(Duration.INFINITE, GrantReach.AnyRoomOfIssuer))
            else -> AdmissionDecision.Admit(GrantTerms(readmitFor = 1.hours))
        }
    }
    // What the room has heard of the personas its joiners act as, kept for the same reason: a cache
    // that forgets on restart lets a device someone revoked from their persona back in.
    val personas = PersonaCache.open(store, bound = 1024)
    return HostAdmission(policy, revocations, personas)
}
```

**Testing your policy without a room:** `admissionRequest(key, displayName, deviceId, principal)` (`us.tractat.kuilt.session.test`, in `:kuilt-session-test`). In production only the room builds an `AdmissionRequest`, after the joiner has proved it holds `key`, so its constructor is kept for kuilt's own modules behind `@SessionInternalApi`. Do not stand up a room, or a fake handshake, to unit-test `decide`. This factory builds the request the room would build, with no proof checked, so it is gated by `@AdmissionTestApi` (`RequiresOptIn` at `ERROR`, no stability promise): opt in on the test class, never module-wide in production code.

<!-- verbatim from kuilt-session-test/src/commonSamples/kotlin/us/tractat/kuilt/session/test/AdmissionSamples.kt#admissionPolicyTestSample -->
```kotlin
@OptIn(AdmissionTestApi::class)
public suspend fun admissionPolicyTestSample(blocked: DidKey, stranger: DidKey): List<AdmissionDecision> {
    // Your policy, as your app would hand it to the room. Decide on the key; the name is say-so.
    val blockedList = setOf(blocked)
    val policy = AdmissionPolicy { request ->
        if (request.key in blockedList) {
            AdmissionDecision.Reject(RejectCode.Unknown("blocked"))
        } else {
            AdmissionDecision.Admit(GrantTerms(readmitFor = 1.hours))
        }
    }
    // The requests the room would build once each joiner had proved its key.
    return listOf(
        policy.decide(admissionRequest(blocked, displayName = "Mallory")),
        policy.decide(admissionRequest(stranger, displayName = "Ada", deviceId = "phone-1")),
    )
}
```

**The key on a roster:** `Member.key`. A room proves every key at the door: the host challenges each joiner and admits it only once it has signed a proof under the key its Hello named, and the host signs its own challenge too. So on the host every member's key is verified, and on a joiner the host's own entry is; every *other* entry on a joiner's roster is host-asserted, carried on the host's Welcome. Do not hand-roll a second handshake to "check" a key the room already proved. Two limits, both stated in `Member`'s KDoc. **The key binds the handshake, not later frames:** on a `Mesh`, a link that later takes a member's peer id (#2387) sends frames under that member's key, so a `HostedOverlay` deployment should use a binding `LinkAdmission` until #2387 lands. **A key is not unique:** two tabs of one browser share one key and hold two seats, so never look a member up by its key alone.

**Revoking a device from a room you host:** `HostAdmission.revocations`. Do not keep a second "lost devices" list beside the room, or end a lost phone's membership by hand. Revoke the key in the list the room's `HostAdmission` holds, the one it checks every returning device against. One cutoff voids two things, each by its own date: every **pass** issued to that key before the cutoff, by the pass's `issuedAt`, and every **seat** whose membership was admitted before it, by the admission instant, which a seat taken over under a new id keeps. When the device next says Hello:

- **Holding only passes issued before the cutoff**, it goes to your `AdmissionPolicy` as a newcomer. When the Hello claims a voided seat's own peer id, that seat is let go only if the policy admits the device; a policy that refuses, fails or stalls leaves the seat as it was, held until its hold runs out.
- **Holding a pass issued at or after the cutoff**, which a later admission gave it, it comes back on that pass without asking the policy, marked as returning. When the Hello claims a voided seat's own peer id, that seat is let go first.
- **Under a new peer id**, which is what an app relaunched after a kill normally sends, a voided seat is never let go or taken over. The device is decided as if that seat were not there, and the seat ends when its hold does, whatever the policy says. So a lost phone that is found and reopened gets in, if it does, as a new member, and its old seat runs out beside it.

A device in the room now keeps its seat, but its pass is no longer renewed, so it runs out. Revoking is not a ban: a device the policy admits again gets a fresh pass, dated after the cutoff, that works. To keep it out, refuse it in the policy too: every Hello it sends is then refused, and a seat it still held ends when its hold does. `RoomConformanceSuite.revokedSubjectIsVetted` pins the newcomer and the fresh-pass outcomes. In `:kuilt-session`, `HostAdmissionPolicyTest` pins the seat (`aRevokedDevicesHeldSeatGoesToThePolicy`, `aRevokedDevicesHeldSeatStaysHeldWhenThePolicyRefuses`, `aRevokedDevicesPartitionedSeatIsNotTakenOverUnderANewId`), `ReturningAdmissionTest.aRevokedSeatIsReleasedForAPassIssuedAfterTheCutoff` the pass dated after it, and `GrantIssueTest.revokedPresentMemberStopsReceivingRefreshes` the device still in the room.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#revokeALostDeviceSample -->
```kotlin
public suspend fun revokeALostDeviceSample(admission: HostAdmission, lost: DidKey, clock: () -> Instant) {
    // One past the clock, so a pass issued in this same millisecond is void too.
    admission.revocations.revoke(lost, notBefore = clock().toEpochMilliseconds() + 1)
}
```

**A persona's name, read and checked:** `PersonaId` and `PersonaStatement`. One face a person shows to rooms, the same on every device they own, and you are reaching for parsing a "profile id" off the wire by hand, a hash of a public key, or a hand-rolled check of a signed record saying which keys speak for someone. A persona is named by its first statement, the `Inception`: `PersonaId` is `persona:z` followed by base58btc of the SHA-256 of that statement's signed bytes, so no one can pick a name another persona has. `PersonaId.parse` reads a name from outside, `null` for anything else. `PersonaStatement.decode` reads a statement's bytes back, `null` on anything malformed, and `verifiedSigners()` answers which keys signed it: empty when no signature by the proposer checks out, since such a statement is evidence of nothing, while a bad co-signature drops only itself. The proposer is judged by key, so a garbage copy of its signature listed beside a good one changes nothing. The hash covers the signed layout and not the signatures, so every copy of one statement has one name. Do not mint a persona with `Inception.create`: it is `@IdentityInternalApi` and does not store the first key's chain head before the statement leaves the device.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleCheckInception -->
```kotlin
internal suspend fun sampleCheckInception(name: String, wire: ByteArray): Boolean {
    // A persona's name, as it arrives from outside: a peer, a QR code, a saved file. Anything else is null.
    val persona = PersonaId.parse(name) ?: return false

    // Its first statement, as bytes from a peer: null on anything malformed.
    val inception = PersonaStatement.decode(wire) as? Inception ?: return false

    // The inception founds the persona its own hash names, and its first key must have signed it.
    // verifiedSigners() is empty when no signature by the proposer checks out.
    return inception.persona == persona && inception.firstKey in inception.verifiedSigners()
}
```

**A persona's key, and the chain it signs:** `PersonaKeyStore`, which every `DeviceKeyStore` is. Each persona a device holds has its own key, kept under a random local handle, and you are reaching for a key file per profile, a "last seq" counter saved beside it, or a hash chain of what the key signed. `newPersonaKey()` makes one, with a separate sealing key; `personaKey(handle)` reads it back. `PersonaDeviceKey.signNext(compose, wire)` hands `compose` the next seq and the hash of the last layout, signs what it returns (persona statements only), and keeps the wire form as the key's head, `lastSigned()`, in one write before it returns. A crash or a failed write keeps nothing, and a restore never rewinds the head without the key: either the head is written with the key record, or the key is never rewritten and the head is kept where no backup restores it alone (each store's KDoc says which, and any path it leaves open). `DeviceKeyStore.forget()` erases every persona key with the device key. Test a store of your own with `DeviceKeyStoreConformanceSuite`, which runs the persona properties too, over the fixture its `newPersonaFixture()` returns.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaKeySamples.kt#samplePersonaKeyStore -->
```kotlin
internal suspend fun samplePersonaKeyStore() {
    // Every DeviceKeyStore keeps one persona key per persona, under a random local handle. An app
    // uses a platform store; this one forgets with the process.
    val store: DeviceKeyStore = InMemoryDeviceKeyStore()
    val key = store.newPersonaKey()
    check(key.lastSigned() == null)

    // signNext hands compose the next seq and the hash of the last layout, signs what compose
    // returns, and keeps the wire form as the key's head before returning it.
    val first = key.signNext(
        compose = { seq, prev -> personaLayout(seq, prev) },
        wire = { layout, signature -> layout + signature.value },
    )
    check(first.signature.signer == key.id)
    check(key.lastSigned().contentEquals(first.layout + first.signature.value))

    // The same handle, read back, is the same key with the same head.
    val again = checkNotNull(store.personaKey(key.handle))
    check(again.id == key.id && again.lastSigned().contentEquals(key.lastSigned()))

    // Forgetting the handle erases the key and its head.
    store.forgetPersonaKey(key.handle)
    check(store.personaKey(key.handle) == null && store.personaKeyHandles().isEmpty())

    // Forgetting the device erases every persona key with the device key and its grants.
    store.newPersonaKey()
    store.forget()
    check(store.personaKeyHandles().isEmpty())
}
```

**Which of a persona's devices still count:** `PersonaGraph`. A persona's devices add and remove each other by signing statements, those statements reach each device in any order, and you are reaching for a hand-merged list of "valid keys", a check for a device that signed two things at once, or a queue of statements whose parents have not arrived yet. `PersonaGraph.of(inception, scheme)` starts the graph; `merge(statements, scheme)` takes in more and returns a `PersonaMerge` whose `graph.validKeys` answers the question, by the persona's rules, the same on every device that holds the same statements. `endorsementsNotBy(myDevices)` and `newForks` are the news to show the person. The graph stores each statement as its layout and its proposer's smallest good signature, and discards every other entry, so a stranger's co-signature changes nothing. A statement whose context has not arrived waits in `held`, never judged, at most `MAX_HELD` of them.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaGraphSamples.kt#samplePersonaGraph -->
```kotlin
internal suspend fun samplePersonaGraph(inception: Inception, received: List<ByteArray>, myDevices: Set<DidKey>): Pair<Map<DidKey, DeviceRank>, List<String>> {
    // A persona's graph starts from its inception, whose first key is its first device.
    val graph = checkNotNull(PersonaGraph.of(inception, KeyScheme.P256))
    check(graph.validKeys == mapOf(inception.firstKey to DeviceRank.Trusted))

    // Statements arrive as bytes, from another device or a room, in any order.
    val merge = graph.merge(received.mapNotNull { PersonaStatement.decode(it) }, KeyScheme.P256)

    // News for the person: a device none of theirs added, or a key that signed two things at once.
    val news = merge.endorsementsNotBy(myDevices).map { "a new device was added: ${it.key.value}" } +
        merge.newForks.map { "something odd happened on ${it.key.value}" }

    // Which of my devices still count?
    return merge.graph.validKeys to news
}
```

**Signing as one of a persona's keys:** `hasAuthorityAsDevice` and `hasAuthorityAsRecovery`. To sign the next statement, `authorityContextAsDevice(myKey)` is the context to sign from and `hasAuthorityAsDevice(myKey)` says whether what you sign there will count; the context always names the inception, so its being non-empty says nothing. For a recovery method, ask `hasAuthorityAsRecovery(method)` and `authorityContextAsRecovery(method)` with its `RecordedRecovery`. One key can be both a device and the key behind a passkey, so each call names the role. `hasAuthority(key)` and `authorityContext(key)`, which guess it, are deprecated: they read a device whose passkey's statement was refused as the recovery method.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaAuthoritySamples.kt#sampleSignAsDevice -->
```kotlin
internal fun sampleSignAsDevice(graph: PersonaGraph, myKey: DidKey): List<ContextEntry>? {
    // Would what this device signs count? A key can also be the one behind a recovery passkey, so say
    // which role you mean. A device revoked by another still answers true: isValid is the host's question.
    if (!graph.hasAuthorityAsDevice(myKey)) return null
    // What the next statement signs from. It always names the inception, so its size proves nothing.
    return graph.authorityContextAsDevice(myKey)
}
```

**Writing to a persona:** `PersonaStore.endorse` and the writes on `PersonaGraph`. You are minting a persona, adding a device to it, or removing one, and you are reaching for a "last seq" bumped by hand, a statement signed from whatever the device last saw, or a check that a revocation does not cut off the device signing it. `PersonaStore.mint(random, recovery)` mints the persona. Add a device through the store: `endorse(persona, by, key, sealingKey, rank)` signs as a device, through the key's `signNext`, so the statement is the key's head before it leaves, and keeps it; `endorseAsRecovery` signs as a recovery method. Both read the store's own graph and recovery index, so an endorsement of a key the persona commits as a passkey is refused with no index for you to pass. Remove a device through the store too: `revoke(persona, by, key)` signs the same way and keeps the revocation, so a trusted device revokes a lost one in one call; `revokeAsRecovery` signs as a recovery method and keeps it too, which is how a persona with no trusted device left removes a lost one. The endorsements return `PersonaWrite.Written` with the statement to send, and the revocations `RevocationOutcome.Revoked` with the revocation and its `hostsToTell`: the issuers of the passes this device holds for the persona. Rejoin each as the persona, and the admission carries the revocation to it. A host only the revoked device visited is not named, since its pass lives on that device; it admits the revoked key until that pass runs out, so pick short pass terms. Each refuses with a reason and nothing signed (`PersonaWrite.Refused`, `RevocationOutcome.Refused`): an ordinary device, a retired persona, a stale graph, an endorsement of a passkey's key. To retire a persona, call `PersonaStore.retire` or `retireAsRecovery` (*Retiring a persona*, below), never `retire` on the graph: merging a retirement erases the persona's passes, and with them the only record of which hosts to tell. A revocation always keeps the writer's own chain: revoking the first key extends `keep` through the writer's own parent, and a revocation that would cut the writer off is refused.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaWritesSamples.kt#samplePersonaWrites -->
```kotlin
internal suspend fun samplePersonaWrites(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random, recoveryKey: DidKey): PersonaGraph {
    // A persona starts with this device's key and a recovery method: one written-down key.
    val personas = PersonaStore.open(durable, keys)
    val phone = personas.mint(secureRandom, recovery = listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey) }))

    // The phone adds a laptop. The store signs through the key, which keeps it as its head first,
    // reads this device's recovery index so it never endorses a passkey's key, and keeps the result.
    val laptop = keys.newPersonaKey()
    when (val write = personas.endorse(phone.id, by = phone.key, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted)) {
        is PersonaWrite.Written -> check(personas.graph(phone.id)?.isValid(laptop.id) == true)
        is PersonaWrite.Refused -> error(write.reason)
    }

    // The laptop replaces the phone. Revoking the first key keeps the laptop's own chain, always,
    // and the store keeps the revocation before it returns, as it keeps an endorsement. The answer
    // names the hosts this device holds passes from: rejoin each as the persona to tell it.
    val revoked = personas.revoke(phone.id, by = laptop, key = phone.key.id)
    check(revoked is RevocationOutcome.Revoked && revoked.hostsToTell.isEmpty()) // no host has let this persona in yet
    val after = checkNotNull(personas.graph(phone.id))
    check(!after.isValid(phone.key.id) && after.isValid(laptop.id))

    // A device cannot retire a persona that has a recovery method: only the method can. Retire
    // through the store, which reads the hosts to tell before the retirement erases the passes.
    check(personas.retire(phone.id, by = laptop) is RetirementOutcome.Refused)
    return after
}
```

**A host's record of other people's personas:** `PersonaCache`. Joiners present their persona's statements, and you are reaching for a per-person list of keys, a cache of what each joiner brought, or a map of every persona anyone ever presented. `PersonaCache.open(store, bound, scheme)` keeps one `PersonaGraph` per persona, across restarts. `merge(persona, statements, presenterAdmitted, now)` caches a persona only once you admitted a device presenting it or issued it a pass that has not run out, so throwaway personas buy nothing; `now` is the time on the clock you judge passes by. `presenterAdmitted` is about the device in front of you: from a joiner you refuse it is `false` even when its persona holds a pass, and then only the revocations and retirements that stand are taken. `recordPassIssuedTo(persona, notAfter)` pins that persona's entry until the latest pass recorded for it has run out, by `GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS`. A persona holding a standing revocation, or a standing reveal of a passkey's key that kills an endorsement, is pinned by it for good, and a retired persona keeps a tombstone that is never evicted. Everything else, a persona whose last pass has lapsed included, is evicted least recently admitted first past `bound`. Throwaway personas under an open policy therefore cannot push a revocation out, and leave the cache once their passes lapse, so long as the passes expire: on terms with no expiry (`GrantTerms(Duration.INFINITE)`, a pass of `Grant.NO_EXPIRY`) every persona a room admits is pinned forever. `revocationCap` counts every entry the bound can never evict: a standing revocation or reveal, a tombstone, and a pass with no expiry, whatever else the entry holds, so retiring a revoked persona keeps it counted. Reaching the cap logs a warning each time and evicts nothing. To ask whether a key speaks for a persona now, use `graph(persona)?.isValid(key)`, never `hasAuthority`, which a revoked device keeps in its own context.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaCacheSamples.kt#samplePersonaCache -->
```kotlin
internal suspend fun samplePersonaCache(store: DurableStore, persona: PersonaId, presented: List<ByteArray>, key: DidKey, admitted: Boolean, now: Long, passNotAfter: Long): Boolean {
    // One cache per host, kept across restarts; at most 500 personas beyond the ones it never evicts.
    val cache = PersonaCache.open(store, bound = 500)

    // A joiner presents the persona it acts as and its statements. Admitted, they are cached; refused,
    // only the revocations and retirements that stand reach a persona already cached.
    cache.merge(persona, presented.mapNotNull { PersonaStatement.decode(it) }, presenterAdmitted = admitted, now = now)

    // A pass you issue the persona pins its entry until the pass runs out (its Grant.notAfter), so
    // news of the persona is kept while the pass may come back. `now` is the clock you judge passes by.
    if (admitted) cache.recordPassIssuedTo(persona, passNotAfter)

    // Does this key speak for the persona now? Ask isValid, never hasAuthorityAsDevice, a writer's question.
    return cache.graph(persona)?.isValid(key) == true
}
```

**A room that remembers what a persona's devices told it:** `HostAdmission.personas`. A guest revoked her stolen laptop from her phone, the phone has been in your room since, and the laptop comes back showing statements that never mention the revocation; you are reaching for a "revoked keys" set beside the room, or a re-check of every member's persona on a timer. Pass the host's `PersonaCache` as the third argument of `HostAdmission(policy, revocations, personas)`, kept as you keep the revocations. The room judges every persona joiner on what it shows beside what the cache holds of that persona, so a revocation or retirement the host has merged for a persona it holds refuses a key whose own statements leave it out (`RejectCode.PersonaUnproven`). The room issues a pass to every persona it admits, and a pass pins that persona's cache entry until it runs out, on the room's clock, so a room's cache evicts an admitted persona only once its last pass has lapsed, and a revocation it heard pins its persona for good (#4159). The room reads the cache when it decides the seat, never at the Hello, and judges again if a merge changed the entry meanwhile. Nothing is cached before it is judged: a joiner's standing revocations and retirements go in once its proof is judged, before the policy decides it, and the rest of what it showed only once it is admitted. The room refuses a cache that checks signatures in another key scheme than its device's; in a test on `fakeKeyStore`, build it with `fakePersonaCache()`.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#hostAdmissionSample -->
```kotlin
    // What the room has heard of the personas its joiners act as, kept for the same reason: a cache
    // that forgets on restart lets a device someone revoked from their persona back in.
    val personas = PersonaCache.open(store, bound = 1024)
    return HostAdmission(policy, revocations, personas)
```

**A device's personas:** `PersonaStore`. You want an identity with no sign-up, a device id per persona, a list of the personas this device holds, or the graphs kept across launches, and you are reaching for a map from profile to key file, a device id copied into every profile, or a sweep that deletes key files no profile names. `PersonaStore.open(durable, keys)` reads them back, checking statements in the key store's own scheme, so no opt-in is needed. `mint(random)` makes a persona whose first key is this device's, and its `StoredPersona.localDeviceId` is the device id to send as it: random, and never shared with another persona. Write through the store (`endorse`), and merge every other write and every statement another device sends through `merge(persona, statements)`, so the next launch has it. A key another device endorsed joins with `adopt(key, graph)`, at the next generation when this device held the persona before. A key no persona names is `pending`, never deleted for being missing; `reclaimPending` is the only delete. Each change is written whole before it is visible, so a failed write changes nothing and a retry redoes it.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#samplePersonaStore -->
```kotlin
internal suspend fun samplePersonaStore(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random): StoredPersona {
    // One store per device: which persona each key is for, and each persona's graph.
    val personas = PersonaStore.open(durable, keys)

    // An identity with no sign-up: a new persona, its first key made on this device.
    val me = personas.mint(secureRandom)

    // The device id to send as this persona: random, and never shared with another persona.
    val other = personas.mint(secureRandom)
    check(me.localDeviceId != other.localDeviceId)

    // Write through the store: it keeps every write, so the next launch reads it back.
    val laptop = keys.newPersonaKey()
    check(personas.endorse(me.id, by = me.key, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted) is PersonaWrite.Written)

    val nextLaunch = PersonaStore.open(durable, keys)
    check(nextLaunch.graph(me.id)?.isValid(laptop.id) == true)
    return nextLaunch.personas().single { it.id == me.id }
}
```

**A mint that threw is finished by the next one:** call `mint` again, and do not check for or dedupe the persona yourself. A mint can throw after its key signed the persona's first statement, when the store's last write fails. The next `mint` finishes that persona on the same key, so the device ends with one persona, not two. A mint with recovery methods writes them to the store first, a passkey's rpId and credential id included, before its key signs. Its retry finishes with those and asks no source, so a passkey is made once even across a crash or a page reload. Before that first write lands nothing is kept, so pass the same source objects to every retry. A passkey source keeps what it made, and a new one would make a second passkey. A mint with no recovery methods keeps nothing first. Retried with recovery sources that commit to something else, it throws `UnfinishedMintException`, naming the key and the persona: mint with the first call's recovery, or `reclaimPending(handle)` and mint anew. A key the store cannot read just now throws `UnreadableMintKeyException`, which names it the same way, and every mint throws it until the key reads, across a reopen too when its mint kept recovery methods. `pending` leaves out a key whose mint kept its methods, since the next mint finishes it, so the handle the exception names is the way out when the key never reads back. `reclaimPending(handle)` erases the key and drops what its mint kept, so the next mint asks its sources again, and a passkey source may make a second passkey: the first is a stray the browser still lists. A forget that runs meanwhile wins: the mint throws. `forgetPersonas` and `forgetAll` erase its key and what it kept, so the next mint makes a new key and asks its sources again. A `forget` of another persona erases neither, so the next mint finishes the same key. A process that dies first leaves the key to the next `open`, which binds it with the methods its mint kept.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#sampleRetryMint -->
```kotlin
internal suspend fun sampleRetryMint(personas: PersonaStore, secureRandom: Random, recovery: List<RecoveryKeySource>): StoredPersona {
    // A mint whose write failed is finished by the next mint, on the same key: never a second persona.
    // Pass the same source objects to every retry: a passkey source keeps the passkey it made, so a
    // retry whose first write never landed commits that passkey rather than making another.
    return try {
        personas.mint(secureRandom, recovery)
    } catch (unfinished: UnfinishedMintException) {
        // An earlier mint with no recovery methods signed a persona and failed to keep it.
        // Mint again with that call's recovery to finish it, or erase its key and mint anew.
        personas.reclaimPending(unfinished.handle)
        personas.mint(secureRandom, recovery)
    }
}
```

**Forgetting a persona, and the recovery methods that serve only it:** `PersonaStore.forget`, `forgetAll` and the recovery index. You want to delete one profile from this device, wipe everything when someone deletes their account, or ask which passkey nothing else needs once a board is gone, and you are reaching for a loop deleting key files, an account deletion that misses the passes, or a list of recovery keys written into a statement. `mint` notes on this device which recovery method serves which persona, in the same write as the persona: a `RecordedRecovery.P256` key, or a `RecordedRecovery.Passkey` with its rpId, which `PersonaStore.endorse` reads to refuse an endorsement of the passkey's key; no statement carries it. `recordRecovery(persona, recorded)` notes one the mint did not make. A passkey's rpId must be the one the persona commits, byte for byte, or it throws `PasskeyNotCommittedException`. A P-256 key must be one the persona commits as a P-256 key, and it never replaces a passkey recorded under the same key, which would drop its rpId; either refusal is an `IllegalArgumentException`. A passkey is never kept without its rpId, and one an earlier build kept that way is not read back. `recoveryMethodsServingOnly(persona)` answers the ones no other persona here shares, so ask before forgetting. `forget(persona)` erases every key this device had for the persona with its head, the passes naming it, its graph, its device id and its index entry, and tells no one; a retired persona leaves its `tombstone`. `forgetPersonas()` does that for every persona, erases the keys no persona names, and keeps the device key and the passes key hosts gave the device itself. `forgetAll()` erases every persona and the device key with them (`DeviceKeyStore.forget`). `forgetAll(keep)` erases the device key too but keeps the personas it names, say a guest profile that outlives a deleted account: each keeps its graph, its keys and the passes naming it, and signs on under the new device key. A pass that also names the old device key goes, and so does one this build cannot read; when the key store cannot read its pass record back, every pass goes. Each marks the store before it erases anything, so the next `open` finishes one a crash cut short; one the key store refuses there keeps its mark and hides only its persona. A `forgetAll(keep)` cut short is never narrowed: until it finishes, every other change refuses, and so does a `forgetAll` keeping anything else, naming the kept personas; finish it with the same `keep`, or let the next `open` finish it. End the rooms built on the store first. A host's `PersonaCache` and `RevocationList` live in their own store entries; delete those too.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#sampleForgetPersona -->
```kotlin
internal suspend fun sampleForgetPersona(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random, recoveryKey: DidKey) {
    val personas = PersonaStore.open(durable, keys)
    // A written-down key is not a passkey, so it has no rpId. Each mint notes on this device alone
    // which recovery method serves which persona, in the same write as the persona itself.
    val recovery = listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey) })
    val board = personas.mint(secureRandom, recovery)
    val home = personas.mint(secureRandom, recovery)
    check(personas.recoveryMethods(home.id) == listOf(RecordedRecovery.P256(recoveryKey)))

    // Before forgetting: what serves this persona and nothing else, for the app to offer to remove.
    check(personas.recoveryMethodsServingOnly(board.id).isEmpty()) // the key serves home too

    // Forget one persona: its keys, passes, graph and device id go, and no one is told.
    personas.forget(board.id)
    check(personas.graph(board.id) == null)

    // Deleting the account: every persona and the device key, but a profile the app keeps, such as a
    // guest's, with its keys and passes. `forgetAll()` keeps nothing.
    personas.forgetAll(keep = setOf(home.id))
    check(personas.personas().map { it.id } == listOf(home.id))
}
```

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#sampleForgetPersonas -->
```kotlin
internal suspend fun sampleForgetPersonas(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random) {
    val personas = PersonaStore.open(durable, keys)
    personas.mint(secureRandom)
    personas.mint(secureRandom)
    val device = keys.deviceKey().id

    // End every room acting as a persona first. Then every persona goes, and the device stays.
    personas.forgetPersonas()
    check(personas.personas().isEmpty())
    check(keys.deviceKey().id == device)
}
```

**Which personas are still here, the hidden ones included:** `PersonaStore.withheldPersonas` and `keyHandles`. You want to tell someone that no profile is left on their device, and you are reaching for an empty `personas()`, or for guessing at a hidden one from the key handles no profile names. `personas()` leaves out a persona whose current key is gone or did not read at `open` (`WithheldReason.CurrentKeyNotRead`), and one whose forget the key store refused (`ForgetUnfinished`). `withheldPersonas()` lists each with its id, which `forget` takes. `keyHandles(persona)` lists this device's keys for one persona, former keys first and the current one last, for shown and hidden personas alike. It is what the store recorded, so a handle that `personaKeyHandles()` no longer lists is a key the device has lost. Do not count keys from `StoredPersona.generation`: a former key that `open` found leaves it unchanged. While a `forgetAll` is unfinished, what it is erasing is in neither list; `pending()` lists the keys not erased yet.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#sampleWithheldPersonas -->
```kotlin
internal suspend fun sampleWithheldPersonas(personas: PersonaStore, keys: DeviceKeyStore, keep: Set<PersonaId>): Boolean {
    // Forget every persona but the ones to keep, with the device's own key left alone. personas() leaves
    // out one whose key did not read, and one whose forget never finished; withheldPersonas() lists both.
    val held = personas.personas().map { it.id } + personas.withheldPersonas().map { it.id }
    held.filter { it !in keep }.forEach { personas.forget(it) }

    // A kept persona's keys, former ones included. One the key store no longer lists is lost.
    val listed = keys.personaKeyHandles().toSet()
    val lost = keep.flatMap { personas.keyHandles(it) }.filter { it !in listed }
    return lost.isEmpty() && personas.withheldPersonas().isEmpty()
}
```

**Retiring a persona:** `PersonaStore.retire` and `retireAsRecovery` → `RetirementOutcome`. You want to end a persona for good when its board is deleted, so no key speaks for it again and every pass it holds or issued is void, and you are reaching for a "deleted" flag of your own, a list of servers to notify kept by hand, or deleting its passes yourself. `retire(persona, by)` signs with one of this device's keys for a persona that commits no recovery method; one that commits one is retired only by `retireAsRecovery(persona, by)`, so a stolen device cannot. Either completes on this device alone, with no host reachable: the retirement is kept, the passes naming the persona or its keys are erased, and the persona stays held, retired, so a room acting as it still carries the retirement to a host. `Retired` names the hosts to tell, the issuer of every pass the persona held, read before those passes are erased, so keep the list until each has heard: nothing on the device can answer it again. A host that never hears still admits a device holding an unexpired pass from it. It also names the recovery methods nothing else here needs. `Refused` means nothing was signed: the persona was retired already, or the signer had no authority. An ephemeral persona is never retired; it ends with its process. `forget` it afterwards to keep only its `tombstone`. End the rooms acting as the persona first, as for `forget`: a pass a room keeps mid-retirement is erased without its host named. And a call that throws once the retirement is kept, from the erase or a crash, loses the hosts: a retry is `Refused`, and the next `open` erases the passes they are read from (#4177 tracks keeping them).

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#sampleRetirePersona -->
```kotlin
internal suspend fun sampleRetirePersona(personas: PersonaStore, secureRandom: Random, recoveryKey: StatementSigner): RetirementOutcome.Retired {
    // A board's owner holds a persona protected by a recovery method from the start.
    val board = personas.mint(secureRandom, listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey.key) }))

    // Deleting the board retires its persona: on this device alone, with no host reachable. Only the
    // recovery method can, so a stolen device cannot.
    check(personas.retire(board.id, by = board.key) is RetirementOutcome.Refused)
    val retired = personas.retireAsRecovery(board.id, by = recoveryKey) as RetirementOutcome.Retired

    // What next: show the tombstone to each host that let the persona in (joining as it carries it),
    // and offer to remove the recovery methods nothing else needs.
    check(retired.recoveryMethodsToOffer == listOf(recoveryKey.key))

    // Forgetting a retired persona keeps its tombstone, to show a host that has not heard.
    personas.forget(board.id)
    check(personas.tombstone(board.id)?.isRetired == true)
    return retired
}
```

**Protecting a board with Touch ID or a passkey:** `BrowserPasskeys` (wasmJs). You want a browser board's owner to be able to recover or retire its persona with a passkey, and you are reaching for a WebAuthn wrapper of your own, a passkey's rpId recorded by hand after the mint, or a passkey on a LAN-IP or `localhost` board. Ask `BrowserPasskeys.availability(rpId)` first: a passkey's signature counts only from the origin `https://<rpId>`, so an IP address, `localhost`, an insecure page or a page on another origin each answer why not. Pass `recoveryKeySource(rpId, userName)` to `PersonaStore.mint`: the browser makes one ES256 passkey, the inception commits to it under its rpId, and the store records the rpId and the credential id in the same write, so the guard against endorsing the passkey's key never waits on a call you might forget. To sign later, `BrowserPasskey(recorded)` rebuilds it from `recoveryMethods`, and is the `StatementSigner` that `retireAsRecovery` and `endorseAsRecovery` take. **The rpId must be dedicated to persona signing and never used for ordinary logins**: a login and a statement signature are the same touch over a challenge the page picks, and no verifier can tell them apart.

<!-- verbatim from kuilt-identity/src/wasmJsTest/kotlin/us/tractat/kuilt/identity/BrowserPasskeysSamples.kt#sampleProtectABoardWithAPasskey -->
```kotlin
internal suspend fun sampleProtectABoardWithAPasskey(personas: PersonaStore, secureRandom: Random): RetirementOutcome? {
    // The rpId is the board's own domain, kept for persona signing alone: never for ordinary logins.
    val rpId = "board.example"
    // Offer a passkey only where its signatures will count: not on an IP or localhost, and only from https://board.example.
    if (BrowserPasskeys.availability(rpId) != PasskeyAvailability.Available) return null

    // The mint makes the passkey (the browser asks the person), commits to it under its rpId, and
    // records the rpId and the credential id with the persona, so nothing is left to record by hand.
    val board = personas.mint(secureRandom, listOf(BrowserPasskeys.recoveryKeySource(rpId, userName = "Ada's board")))

    // Later, deleting the board: the passkey, rebuilt from the record, retires the persona.
    val passkey = BrowserPasskey(personas.recoveryMethods(board.id).filterIsInstance<RecordedRecovery.Passkey>().single())
    return personas.retireAsRecovery(board.id, by = passkey)
}
```

**Passkeys from an Android app:** `DeviceKeyStore.acceptingPasskeyOrigins`. Your Android app signs persona statements with a passkey through Credential Manager, every one is refused, and you are reaching for a key store wrapper of your own, a rewritten client-data origin, or a check that skips the origin. Android writes the app's own origin into every assertion, `android:apk-key-hash:` and the unpadded base64url of its signing certificate's SHA-256, never `https://<rpId>`, and the app cannot change it. Name one `PasskeyOrigin.androidApp(certificateSha256)` per certificate the app ships with, release and debug, and list them once on the key store. The returned store is the same store in every other way. Its key scheme carries the list, so a `PersonaStore`, a `DeviceProofGate` and every room built on it accept exactly those origins, compared as strings. Every peer that judges the statements lists the same origins, the host included: build its `PersonaCache` from the same store (`PersonaCache.inMemory(bound, keys)` or `open(store, bound, keys)`), since a room refuses to start beside a cache whose list differs. A host that lists nothing refuses the persona those statements made, `RejectCode.PersonaUnproven`.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PasskeySamples.kt#sampleAndroidPasskeyOrigins -->
```kotlin
// An Android app's passkey signs from "android:apk-key-hash:<its signing cert's SHA-256>", never
// from https://<rpId>. List one origin per certificate the app ships with, release and debug.
val origins = setOf(PasskeyOrigin.androidApp(releaseCertSha256), PasskeyOrigin.androidApp(debugCertSha256))

// Set the list once, on the key store, and use this store everywhere: the persona store, the
// device-proof gate and every room built on it accept those origins.
val keys = platformStore.acceptingPasskeyOrigins(origins)

// A host builds its persona cache from the same store. A room refuses to start beside a cache that
// judges passkeys by another list.
return PersonaCache.open(durable, bound = 500, keys)
```

**Joining as a persona, or as the device:** `ActAs`. You want a room to speak as one of the person's personas, or as the plain device when they have chosen none, and you are reaching for a second factory per profile, a key swapped into the store before a join, or a "current profile" read deep inside the room. Every room entry point takes a required `actAs: suspend () -> ActAs`, so a provider may wait on a persona store that answers asynchronously, and a join cancelled while it waits weaves nothing: `SeamRoomFactory`, `SeamHostRoomFactory`, `LoomRoomHost`, `KtorRoomHost` and `NwRoomHost`, and `clusterClient` takes one `ActAs` value for its learner's life. There is no default, so a room never chooses for the app; a device with no personas passes `{ ActAs.Device }`. The factory reads it once at each `host`, `join`, `adopt` and `electLobby`, before the election decides who hosts, and the room keeps that answer for its whole life, through every reconnect and readmission. Change the setting and the next room follows it; a room already running never does. `ActAs.Persona(stored, personas)` signs the room's admission with the persona's key on this device, the `StoredPersona.key` from `PersonaStore`, so the host sees that key and not the device's. It names the persona in that signature and shows the host, beside it, the statements from `personas` that make the key one of the persona's now, at most 16 KiB of them. The host admits the key only when those statements hold it valid for that persona, and refuses `RejectCode.PersonaUnproven`, `RejectCode.UnsupportedAlgorithm` when a statement is signed with an algorithm the host cannot check, or, past 256 KiB, `RejectCode.ProofTooLarge`. It judges what the joiner showed beside what the host's persona cache, `HostAdmission.personas`, already holds of that persona, so a revocation or retirement the host has merged for a persona it holds refuses a key whose own statements leave it out. Such a room keeps the pass the host hands it beside the device's own, since the store holds one pass per signing device, scope and subject (a persona host's devices each keep their own), and it presents only the passes naming the persona or its key. It never answers a host older than protocol 11, which could not check the persona. A host acting as a persona proves it in the `Welcome` it signs. A room acting as a persona also sends the persona's own device id, `StoredPersona.localDeviceId`, and never calls the factory's `deviceId` provider, so a host sees a different id under each persona. Do not hand-roll a device id per profile, or pass the persona's id through `deviceId`: the room picks it. An app that puts one id of its own for the device in its own frames, tokens or seat keys links its personas above kuilt; send `localDeviceId` there too.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleActAs -->
```kotlin
public suspend fun sampleActAs(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    deviceId: () -> String,
    personas: PersonaStore,
    playingAs: suspend () -> StoredPersona?,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        // Required: a room never picks for the app. A device with no personas passes { ActAs.Device }.
        // The provider may suspend: playingAs can read the app's setting from an async store.
        actAs = { playingAs()?.let { ActAs.Persona(it, personas) } ?: ActAs.Device },
        deviceId = deviceId,
    )
    return factory.join(tag, memberName = "Ada")
}
```

**A throwaway room, nothing saved:** `EphemeralPersona` and `ActAs.Ephemeral`. You want a one-off board, a demo or a guest who leaves no trace, and you are reaching for a persona minted into the device's `PersonaStore` and forgotten after, a key the store makes and erases, a random device id per room, or a flag that stops the room keeping its pass. `EphemeralPersona.mint(secureRandom)` makes a persona in memory only: a new key and an inception, written nowhere. Pass it as `actAs = { ActAs.Ephemeral(guest) }`. The room signs with that key and shows a host the inception, so the host admits it as a persona like any other, under whatever `AdmissionPolicy` it runs, and its roster shows no device id: the factory's `deviceId` provider is never called. The room keeps no pass a host hands it and reads none from the store, so nothing on the device changes. Once its seat is gone it comes back on the last pass the host signed it, while the host's record of its departure keeps that, and is vetted as a newcomer after. Hosting, it issues passes as its one key and keeps nothing of itself in the host's persona cache. Its key reaches a room only as a plain `DeviceKey`, never the `PersonaDeviceKey` that `endorse`, `revoke` and the other writes take, so nothing can add a device to it or write to it after its inception. When the process ends it is gone. Two mints share nothing, so mint one per room that should not be linked: one persona in two rooms is one person to a host that sees both. Nothing stays on *this* device, but a host may keep it: a host whose `PersonaCache` is opened over a `DurableStore` pins every persona it issues a pass to until that pass runs out, and an ephemeral joiner's inception is no exception, so it sits in that host's store at least that long, and after it while the cache's bound has room (#4159). The factory still needs its `DeviceKeyStore`, whose key scheme the persona must have been minted in.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleEphemeralRoom -->
```kotlin
public suspend fun sampleEphemeralRoom(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    deviceId: () -> String,
    guest: EphemeralPersona,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        // Signs with the guest's in-memory key. The deviceId provider is never called.
        actAs = { ActAs.Ephemeral(guest) },
        deviceId = deviceId,
    )
    return factory.join(tag, memberName = "Guest")
}
```

**Proving two anonymous tables can't be linked:** `TwoWorldComparison` and `RecordingLoom` (`:kuilt-conformance`). You want a test that a player under a fresh `ActAs.Ephemeral` at each table can't be recognised across them, and you are reaching for a diff of two rooms' traffic, a check that two ids differ, or a read through your own messages for anything stable. Build a co-player's room factory over a `RecordingLoom` at each table, and its `received()` is every raw frame that co-player got, sender id then payload. Play the two tables twice: world A with one device at both, world B with another device at the second and everything else the same, keys, ids, seeds and clock readings included. `TwoWorldComparison.of(oneDevice, twoDevices)` reports every value of 8 bytes or more that world A's two tables share and world B's don't, as `linkingValues`, with hex, text and where each sits; `report()` is the message. Pool colluding co-players' frames into one table's list. kuilt checks its own frames this way in `RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers`, which reds for a kept persona, the device as itself, one explicit peer id and a hub that names the player by its link's id; an app's own frames, display names and lobby presence are its own to check. Assert `runsCompared` before trusting a pass, since empty transcripts share nothing. The hub server, IP addresses and timing are outside what bytes can show.

<!-- verbatim from kuilt-conformance/src/commonSamples/kotlin/us/tractat/kuilt/conformance/samples/TwoWorldComparisonSamples.kt#sampleTwoWorldComparison -->
```kotlin
public fun sampleTwoWorldComparison(
    tableOneWorldA: RecordingLoom,
    tableTwoWorldA: RecordingLoom,
    tableOneWorldB: RecordingLoom,
    tableTwoWorldB: RecordingLoom,
) {
    val comparison = TwoWorldComparison.of(
        oneDevice = RoomTranscripts(tableOneWorldA.received(), tableTwoWorldA.received()),
        twoDevices = RoomTranscripts(tableOneWorldB.received(), tableTwoWorldB.received()),
    )
    // Empty transcripts share nothing: check something was recorded before trusting a pass.
    check(comparison.runsCompared > 0) { "the co-players recorded nothing" }
    // A red names each linking value, as hex and as text, with where it sits at each table.
    check(!comparison.linked) { comparison.report() }
}
```

**A persona's own peer id in each room:** `SeamRoomFactory.derivedPeerId(actAs, tag, loom)` (and `(actAs, pattern, loom)` for a host or lobby). You want two personas on one phone to show a host nothing in common, and you are reaching for a loom per persona, a random peer id per room you then have to save, or a hash of the persona and the room name of your own. A room acting as a persona or an ephemeral persona already presents an id derived from its key on this device and the dialled tag or pattern: `kp-` and about 22 base58 characters, the same after a restart, different in every room and for every persona. Every fabric presents it, except that a stored persona presents one id per hub over a hub link declared per hub (below). A different id per room keeps two personas apart; it does not keep one persona's rooms apart, since every roster names its persona, key and device id in each (`Member`), and a table that must not be linked takes a fresh `ActAs.Ephemeral` (above). Who can link what is decided in `docs/architecture/personas.md`. The factory's one loom weaves each id, so switching persona needs no new loom. `derivedPeerId` is a companion function, so read it before the join, or before any factory exists, to configure with it; pass the loom the factory is built with. Over a loom whose ids are keyed (`TransportCapability.keyedPeerIds`), a `KtorHubLinkLoom` built with `keyedHub = true`, directly or under a `MuxClientLoom`, the id is that `kp-` id as the label of a `KeyedPeerId` under the persona's key, which a keyed hub admits; the hub link loom's weft must dial as the same persona. Declare it only for a hub that keys ids: on a mesh hub every spoke sees every other spoke's id, so the shared key ties the persona's rooms there together for anyone on the hub, not only those sitting in two of them. `ActAs.Device` derives nothing, `derivedPeerId` returns `null`, and the room keeps the id the app gave its loom. A WebSocket host acting as a persona advertises `KtorRoomHost.advertisedPeerId(actAs)`, not its `serverPeerId`: a client signs the id it was told into its proof, so it is refused under any other. Pass `join(tag, memberName, peerId)` to present an id of your own instead, such as a `KeyedPeerId` under a label you chose; an explicit id always wins, and it links whatever it is shared between.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleDerivedPeerId -->
```kotlin
public suspend fun sampleDerivedPeerId(loom: Loom, factory: SeamRoomFactory, persona: ActAs.Persona, tag: Tag): Room {
    val peerId = checkNotNull(SeamRoomFactory.derivedPeerId(persona, tag, loom)) { "a persona always derives an id" }
    println("joining ${tag.sessionName} as $peerId")
    // The factory's actAs provider must answer `persona` at this join for the room to present peerId.
    val room = factory.join(tag, memberName = "Ada")
    if (room.selfId != peerId) {
        // A fabric that shows its own id instead breaks the loom's promise: leave, so no room is left behind.
        room.leave()
        error("${tag.sessionName} presents ${room.selfId}, not $peerId")
    }
    return room
}
```

**One socket for a persona's rooms on a hub:** `DerivedIdScope.PerHub(hubUrl)` on the hub link, as `KtorClientLoom(…, derivedIds = …)` or `KtorHubLinkLoom(…, derivedIds = …)`. Because a persona's id differs per room, a `MuxClientLoom` weaves one base per room for it, so a device in five rooms as one persona opens five sockets. You are reaching for an id of your own hashed from the persona and the hub URL, passed to every `join`. Name the hub on its link instead. The loom then says `TransportCapability.derivedIdScope` is per hub, and a room acting as a stored persona derives its id over the hub's origin and path in place of the room's name: one id in every room on that hub, so the mux carries them on one base. It is still the persona's own key, so two personas never share one, and another hub gets another. The loom dials no other URL. An ephemeral persona stays per room, and the device keeps its loom's id. A keyed hub keys the per-hub id as `<key>/kp-…`. A `CompositeLoom` is always per room, since a ply it attaches later may be a peer fabric. Declare it only for a server, never a link to a player's device.

**Two tabs, or two processes, as one persona in one room:** `SeamRoomFactory(…, instance = tabId)`. Two browser tabs on one origin share one `DeviceKeyStore`, so acting as one persona they hold one key and derive one peer id. In one room the second join then fails on the in-memory loom, and on a server the two take each other's seat. You are reaching for a random suffix per process, an id passed to every `join`, or a lease on a slot in the shared store. Build each process's factory with its own instance name instead: it enters the id every room of that factory derives, hosted, joined or lobbied, so each tab is its own member. Pass a name that is the same when the process comes back and differs between processes: a tab id the app keeps in `sessionStorage` survives a reload and differs per tab. A random name per run costs a reloaded tab its seat. Read the id with the same name, `derivedPeerId(actAs, tag, loom, instance = tabId)`. With no instance, the default, every id is the one derived before instances existed, byte for byte. Acting as the device the name changes nothing, since the loom already gives each seam its own id. A `clusterClient` takes the same `instance` and passes it to the room factory its reconnect loop joins with.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleTabInstance -->
```kotlin
public suspend fun sampleTabInstance(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    persona: ActAs.Persona,
    tabId: String,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        actAs = { persona },
        // Read only by a room acting as the device.
        deviceId = { "this-browser" },
        instance = tabId,
    )
    // Read with the instance the factory was built with, or it is another tab's id.
    val peerId = checkNotNull(SeamRoomFactory.derivedPeerId(persona, tag, loom, instance = tabId)) { "a persona always derives an id" }
    val room = factory.join(tag, memberName = "Ada")
    if (room.selfId != peerId) {
        room.leave()
        error("${tag.sessionName} presents ${room.selfId}, not $peerId")
    }
    return room
}
```

**Recognising a person, not a device:** `Member.persona`. You want one row per player, and you are about to key a scoreboard on `member.key` or on the display name, so the same person on a phone and a laptop counts twice and a person whose key was replaced becomes a stranger. A member admitted as a persona carries it on every roster entry: the host checked it, and every other member hears it from the host, as it hears the key. Merge rows on `member.persona ?: member.key`, which keeps a member admitted as its device a person of its own. The host's own entry on a joiner's roster names no persona yet.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#samplePeopleInRoom -->
```kotlin
public fun samplePeopleInRoom(room: Room): Collection<List<Member>> =
    room.roster.value.groupBy { member -> member.persona ?: member.key }.values
```

That is the whole of it: a store per device that keeps its key (in memory, on the desktop JVM, on iOS, on macOS, on Android and in the browser), the key and its name, the pass and its check, the revocations, the policy, and the room's proof of each key at admission. A device whose seat the host still holds gets it back with no call from the app ([Rejoin & reconnect](#rejoin--reconnect)). Once the seat is gone, the pass the room issued with every admission, and renewed while the member stayed connected, lets the device back in without asking the policy until it runs out or its key is revoked; then the policy decides it as a newcomer.
