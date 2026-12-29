# Presence: who is here right now

A nearby lobby lists the people around you. When someone walks away, their row should go within a few
seconds, on every phone, even though most phones only heard about them from another phone.

**The rulings** (Iain, 2026-12-24, #4390):

1. **No ages.** Devices pass live heartbeats on as they arrive, and never hand a newcomer a stored
   list. A newcomer's lobby fills over about a third of a lease.
2. **Replaying a recording to a newcomer is accepted for now**, and stays documented here.
3. **Every heartbeat is signed.** On an iPhone XS, a 20-device lobby costs about 1% of one core at a
   real lobby's pace, and that was accepted. Android is unmeasured.
4. **`GossipSeam` carries them, in a new relay mode** with a check the app supplies. Presence has no
   relay of its own.
5. **#3685 is fixed first**, by pinging a quiet neighbour until it is heard again. That is done.

The signed statement is `PresenceStatement` in `:kuilt-identity`, the relay is `RelayPolicy.NewestPerAuthor`
in `:kuilt-gossip`, and the board is `LeasedPresence` in `:kuilt-presence`. How to use them is in the guide's
[Who is here right now](../../Writerside/topics/presence.md). Each type's KDoc says what it does. This page
keeps the reasons, and the promises that span the three.

## What this gives, and what it does not

Each device signs "I am here, good for 15 seconds" and says it again every 5. The 15 seconds is its
*lease*. A phone starts a timer when it first hears each one, and drops the row when the timer runs out.

**Between honest devices**, a row goes one lease after its author's last heartbeat, plus the time that
heartbeat spent on its way. No device can see that time without agreed clocks. It is usually
milliseconds, but nothing limits it: a frame can wait in the socket of a phone that is asleep.

**Against a dishonest relay**, one heartbeat can't be used twice on one device. A *recording* can:

- **It can be played to a newcomer.** Someone who kept a departed author's heartbeats can feed them,
  oldest first, to a device that never heard them. Each starts a timer. An hour at one every 5 s is
  720 heartbeats, so a 15 s lease makes a 3-hour ghost.
- **It never goes stale.** No reader compares a heartbeat with its own clock, because a phone with a
  wrong clock would then vanish. So a recording plays as well next week.

**So presence is a hint, never a gate.** A ghost can fill a row. It cannot take a seat: a room admits a
key only when it signs that room's fresh nonce
([`AdmissionProof.kt`](../../kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/AdmissionProof.kt)).

**The known later fix is an echo.** Each heartbeat would also sign the latest counter its author has
heard from each other device, which a recording can't do for a newcomer. Entries would grow with the
lobby, and it is a version 2 of the statement.

## Invariants

1. **A device starts one timer for each author's counter value**, when it first arrives. No later copy
   moves it, whatever signature it carries. Enforcer: tests, `aReplayNeverRestartsTheTimer`, and a control
   keyed on bytes, `control_keyedOnBytesTheTwinRestartsTheTimer`, which shows the twin would.
2. **A device's highest counter for an author only rises while it is remembered.** An entry at or below
   it is ignored. Enforcer: tests, `aDepartureOutlastsOlderHeartbeats` and `aCounterIsNeverForgottenEarly`.
3. **Nothing is believed before its signature is checked.** A forged entry moves no counter and starts
   no timer. Enforcer: tests, `aBadSignatureChangesNothing` (with the highest possible counter) and
   `aForgedPayloadGoesNoFurtherAndChangesNothing`.
4. **A device sends its own entries, and passes on others' only as they arrive.** It never sends an
   entry because it remembers it. Enforcer: a test, `aNewcomerSeesNobodyUntilTheyNextSpeak`.
5. **A timer counts the device's own sleep.** Enforcer: tests, `timersCountSleep` and
   `aDeviceThatWakesDropsWhatLapsedWithinASecond`.

## Current design

### Three modules

No existing module fits the board. `:kuilt-identity` has no network, `:kuilt-gossip` has no keys, and
`:kuilt-session` has no gossip. A session's roster also means *admitted*, which presence must never be
mistaken for.

**`EphemeralMap` answers a different question.** `EphemeralMapTracker` times each slot from when *this*
device received it, and the reader sets the window. Its `relayed` channel starts a full window for every
entry that advances a slot, however old it is. And a `Quilter` never drops a slot and sends its whole
state to each new peer. So a newcomer would be handed every departed device and show each for a full
window, with nobody cheating.

### What is signed

The frame is one kuilt statement and nothing else, 136 bytes plus the scope and the value. It sits in
`:kuilt-identity` beside the admission proof, because the byte layout they share (`Layout`) is internal
there. [`PresenceStatement`](../../kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PresenceStatement.kt)
gives the bytes. **Every byte is signed except the signature**, and each part earns its place:

| Part | Without it |
|---|---|
| tag, version | the signature could pass as another kuilt statement, and there is no room for a version 2 |
| scope | a heartbeat from one board could be replayed on another |
| author key | a reader has no key to check with. Signing it ties the signature to that one key |
| counter | nothing tells a new heartbeat from a repeat |
| lease | a relay could stretch it, or every app would share one |
| value | a relay could rewrite the row |

A lease of 0 means *left*, so a departure needs no field of its own.

**The timer rests on the counter, never on the signature.** ECDSA lets anyone turn one valid signature into
a second valid one. `DidKey.verify` has no check for the twin, and the JDK's provider accepts it. Keyed on
bytes, each entry would get two timers.

### How a heartbeat travels

[`GossipSeam`](../../kuilt-gossip/src/commonMain/kotlin/us/tractat/kuilt/gossip/GossipSeam.kt) carries each
one hop by hop, with no acks, digests or resends. A row survives one lost heartbeat, and not two in a row.

**Presence needs its own way to relay.** Under `RelayPolicy.InOrder`, the default, `GossipSeam` tells a new
frame from a repeat by an unsigned header. So one forged frame can silence a device for good (#4466), a
device that restarts under its old peer id is ignored (#2906), and a newcomer holds each author's first
frame for up to 2 s (#2916). Under
[`RelayPolicy.NewestPerAuthor`](../../kuilt-gossip/src/commonMain/kotlin/us/tractat/kuilt/gossip/RelayPolicy.kt)
a frame is new when its *payload* passes the app's check with a higher counter for its author. Its KDoc
gives the steps. The reasons:

- **The check is two functions, so gossip needs no keys and repeats cost little.** A device hears a copy
  from every neighbour: 19 copies of each heartbeat among 20 devices that all link to each other. Reading
  first drops 18 of them without a signature check. That is about 4 checks a second at a 15 s lease, not 72.
- **One worker checks, relays and delivers**, so one author's entries never swap, and pings never wait
  for a check. A slow check does delay the other links, by that one check.
- **Each link has its own queue, and the queues of eight links that have gone are kept**, since a `leave`
  often comes just before the link drops.
- **Direct sends are given up.** A frame with no gossip header would skip the check. A `Seam` normally
  promises `sendTo`, so `LeasedPresence` keeps the seam to itself.

**A flood of forgeries stops at the first device it reaches**, since a bad frame is not passed on. That
device checks signatures without pause, but the liar fills only its own link's queue, and every other link
still gets its turn. Someone with a valid key can still flood the mesh with real entries of their own.

**A neighbour that stops reading holds up only itself.** kuilt puts no time limit on a send over TCP,
WebSocket or its own TLS sockets, or in memory, so each neighbour has a queue and a sender of its own
(#4482).

- The worker, the app and the other neighbours go on as if nothing had happened, and so do pings.
- A newer entry takes the place of the same author's older one in the queue, so a neighbour that starts
  reading again hears the newest from each author. At 1024 entries or 8 MiB the oldest goes.
- The queue and the send go when the neighbour leaves or the seam closes. `broadcast` does not wait, so
  something said just before a close needs `Seam.flush` first if the link is slow.

**The header is ignored, hop limit included, and each hop writes a new one.** Otherwise a liar could pass
on a genuine heartbeat with a limit of 1: it would arrive first, count as seen, and go no further. The
counter alone stops loops, because each device passes a counter on only once.

**`GossipSeam` keeps no list to hand a newcomer.** It passes each frame once, to the neighbours it has at
that moment. But a backlog acts like a short list: frames that queued while a relay slept go to whoever is
linked when it wakes. A newcomer among them can show a departed device for one lease.

The boards in warp and heddle also broadcast newest-wins entries, so this relay would lose them the 2 s
hold. `Quilter` can't use it: it needs every delta, in order.

### Where the seam sits

**Presence runs its own `GossipSeam` over its own mux channel.** An app with a second overlay on the same
links then pays for two sets of pings: two pings and two pongs on each link every 5 s, about 20 bytes each
before framing.

One seam shared below the mux would save those, but it would have to read channel tags to know which
payloads to check, and run both kinds of relay at once.

### A neighbour that went quiet

**Presence needs this, and `GossipSeam` now does it (#3685).** A neighbour silent for 15 s is no longer
sent to, though its link is up. `Quilter` repairs that gap for data, and nothing does for presence. So
without the fix, a phone that slept 20 s with its links up could wake to a lobby that empties and stays empty.

**Ruled there (2026-12-24): keep pinging the quiet neighbour while it is linked, and send to it again once it is
heard.** Only listening is not enough. When a phone wakes, both sides may have given up on each other, and
then neither one sends. Recovery takes at most two ping intervals, so 10 s, after the phone wakes.

### How long a departed device can read as present

A row's timer starts when the seam delivers the entry. *L* is the signed lease, or the reader's `maxLease`
when that is shorter. *T* is when the author signed its last heartbeat. *U* is the time no timer sees:
transit, the wait for a signature check and for slow neighbours on each hop, and a wait in the socket of a
phone that sleeps.

| Case | Present until, at the latest |
|---|---|
| Honest relays | **T + L + U**, or when a `leave` arrives |
| Dishonest relay, device already holds the last counter | **T + L + U**: a replay does nothing |
| Dishonest relay, device never heard the author, or forgot it | **K × L** after the first replay, at any date |

*K* is how many entries the relay kept that are above the device's highest known counter. A relay that is
the only path between two halves of a mesh can also hold back the last few entries and drip them out.
That is the K × L row, with K the number held back.

### Speaking and leaving

**A first word that nobody heard is said again as soon as there is a neighbour.** The relay takes a moment
to find its neighbours, so an app that opens and publishes at once would otherwise be silent for a third
of a lease. A key that can't sign is the exception: the next try waits its full turn, or a locked key would
be asked without pause.

`leave` signs one departure at the next counter and broadcasts it once. **It is not repeated.** A peer
that misses it drops the row when the last lease runs out, as when a phone dies.

`broadcast` only queues it, and closing the seam drops the queues, so an app that leaves and then closes
could lose it on a slow link. `leave` therefore stops the heartbeats, queues the departure and waits on
`Seam.flush`. It waits for a third of the lease at most. A longer wait gains little, since the row goes
anyway when the last lease runs out.

A device remembers only the departure's counter, like any other. That stops an older heartbeat, still on a
slower path, from bringing the row back. The author returns by publishing again.

"Sent" means that a close cannot throw it away. Most links know that once they have handed it over. One whose transport
can't tell waits until the neighbour's kuilt has read it, so a neighbour whose app has stopped reading uses up that third of a
lease. A link that knows neither answers `FlushOutcome.Unsupported`, and `leave` returns once the seam's own queues are empty.

### Clocks, and a phone that sleeps

Time since delivery is **the larger of two differences: the monotonic clock's and the wall clock's**. Each
device compares only with itself.

The monotonic clock alone is not enough: it stops in deep sleep on Android, and on a Mac's JVM (measured).
Native macOS counts sleep (measured). iOS should too, but neither it nor a browser was measured.

A wall clock set forward clears every row until the next heartbeat. One set back does harm only while
the monotonic clock is stopped too.

A sleeping phone's timers may stop too, so the board looks again at least once a second. The relay's watch
for silent neighbours runs on the monotonic clock alone, so setting the wall clock silences nobody.

### Remembering, in bounded memory

The seam keeps one number for each author, and the board keeps only live rows. So memory grows with
authors and not with heartbeats.

- **A counter outlives every row it guards.** Only time awake counts towards `forgetAfter`, so sleep can
  make it longer and never shorter, and `PresenceConfig` refuses less than twice `maxLease`.
- **A full table refuses a new author**, rather than forget one. So 1024 invented keys can keep newcomers
  off a board for `forgetAfter`, one signature each, but can't push out anyone live or bring back a ghost.
  A board open to strangers can't stop that.

### Restarting

**The counter is the larger of the last one plus 1, and the author's wall clock in milliseconds.** A
device that lost its counter comes back above its old one, with nothing stored. If its clock was also set
back, others ignore it until its clock catches up or they forget it. If it hears one of its own old
entries, its next heartbeat is above it. It doesn't speak at once, or two devices sharing a key would
answer each other without end.

An author that signs the highest possible counter locks out only itself, until it is forgotten.

### Wire compatibility

The statement is new. The gossip frame around it keeps its format, and the session `ProtocolVersion` does
not change. Presence has its own channel, and a mux silently discards a frame for a channel nobody opened,
so an older build ignores it. A seam on the default relay that shared the channel would still pass
heartbeats on, but forgeries and repeats too. An app that moves its lobby over runs both boards for a
release, or accepts that old and new builds don't see each other.

### What would prove this wrong, and the test for each

The invariants name their own tests. These cover the rest:

| It is wrong if… | Test |
|---|---|
| honest devices show someone past T + L + U | `departedDeviceGoesWithinOneLeaseInALine` and `…InTwoClusters`: a seeded mesh with random delays, in virtual time |
| replay costs more than K × L | `aRecordingCostsOneLeasePerEntry`, which pins the known gap |
| a forged header hides a device | `aForgedHeaderMutesNobody` and `anEntryRelayedWithAHopLimitOfOneStillReachesTheFarEnd`, each with a control that shows the harm under `InOrder` |
| a slow check stalls the seam, or a liar's flood starves another link | `aSlowCheckHoldsUpNoPing`, `aFloodOnOneLinkLeavesTheOthersTheirTurn` |
| a neighbour that hangs holds up a relay or a `leave` | `aRelayedFrameThatHangsHoldsUpNobodyElseNewestPerAuthor`, `aNeighbourThatHangsHoldsLeaveForAThirdOfTheLeaseAtMost` |
| a goodbye is lost on a slow link | `aDepartureOnASlowLinkArrivesThoughTheAppClosesNext` |
| the flood never ends without a hop limit | `aRingEndsTheFloodAndTheFarSideHears` |
| a full table erases a live author | `aFloodOfKeysRefusesNewcomersOnly` |
| two targets sign different bytes | `everyTargetSignsTheGoldenLayouts`, `goldenSignaturesVerifyOnEveryTarget` |

No board has run on a real phone asleep, or over real links.

## Future

Nothing.

## Settled — don't reopen

Ruled on #4390, or settled by #4460.

- **An age on each entry, and a snapshot for newcomers.** Ruled first, then replaced by ruling 1. It gave
  the same honest bound with more rules, only to fill a newcomer's lobby sooner.
- **An unsigned heartbeat under one signed binding.** Ruling 3. Any relay could then invent the next
  counter forever, which is the problem this issue is about.
- **An option on `EphemeralMap`.** `:kuilt-identity` depends on its module, so it can't check a signature.
  Its tracker lets a lower counter reopen an expired slot, which is the replay forbidden here. And a new
  field would break the games, heddle and warp frames that carry it.
- **Carrying entries in a `Quilter`.** It hands a newcomer everything it holds, which ruling 1 forbids. It
  also merges a frame before a signature can be checked, and never drops an author.
- **A deadline on the author's wall clock.** Clocks differ, and a wrong one would hide a live author.
- **Counting hops instead of time.** A hop says nothing about how long the entry waited there.
- **`GossipSeam` as it is, with its header fixed.** Stopping a forged header takes a signature on it, which
  brings keys into gossip and changes its wire for everyone. The payload is already signed.
- **`LeasedPresence` doing its own flood.** It meets the same needs, but copies what `GossipSeam` has:
  choosing neighbours, `RandomKRegular` for a big room, and lifecycle. So would a separate gossip type.
- **Signing the end of a hash chain once, and revealing a link per heartbeat.** It was the fallback if
  signing cost too much, and it doesn't.
- **Trying a quiet neighbour again after a back-off** (#3685). Simpler, but it keeps adding dead
  neighbours back.

## Open

Nothing.
