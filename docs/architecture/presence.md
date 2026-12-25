# Presence: who is here right now

A nearby lobby lists the people around you. When someone walks away, their row should go within a few
seconds, on every phone, even though most phones only heard about them from another phone.

**The ruling** (Iain, 2026-12-24, #4390):

> "each presence entry carries its age. Every relay adds the time it held the entry, and a device drops
> it once the age passes the lease its author set, so clocks need not agree. A dishonest relay can
> understate the age, so each distinct signed entry starts the timer only once per device. Whether this
> is a new type beside `EphemeralMap` or an option on it is left to the design."

Nothing here is built yet. The design is [§ Future](#leased-presence).

## What the ruling can and cannot give

**Between honest devices it gives what it promises, less the time nobody can measure.** A row goes one
lease after its author's last entry, plus the time that entry spent on the wire. No device can see that
time without agreed clocks. It is usually milliseconds, but nothing limits it: a frame can wait in a
stalled link, or in the socket of a phone that is asleep.

**Against a dishonest relay it stops one entry being replayed twice to one device, and no more.** Two
gaps remain:

- **A recording can be played to a newcomer.** Someone who kept a departed author's entries can feed
  them, oldest first, to a device that never saw them. Each is a distinct signed entry, so each starts
  a timer. An hour of entries at one every 5 s is 720 entries. With a 15 s lease that is 3 hours as a
  ghost.
- **A recording never goes stale.** Nothing in an entry says when it was signed, so it plays as well
  next week.

No rule built only from ages, counters and the reader's own clock can close these. To a newcomer whose only
path is the dishonest relay, a recording and a live author send the same messages. Closing them takes
an answer to something the newcomer said. That is [question 2](#open).

**So presence is a hint, never a gate.** A ghost can fill a row. It cannot take a seat: a room admits a
key only when it signs that room's fresh nonce
([`AdmissionProof.kt`](../../kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/AdmissionProof.kt)).

## Invariants

Each is enforced by a test that [§ Future](#leased-presence) lists, and by nothing until that is built.

1. **A device starts a timer once for each author's counter value.** A second copy never moves it,
   whatever age or signature it carries.
2. **A device's highest counter for an author only rises while it is remembered.** An entry at or below
   it is ignored.
3. **An age is only ever a statement on the wire.** It is not signed, not merged and not compared
   between devices.
4. **Nothing is believed before its signature is checked.** A forged entry moves no counter and starts
   no timer.
5. **Every wait a device can see is counted**, including its own sleep and the time spent checking the
   signature.

## Current design

[`EphemeralMap`](../../kuilt-crdt/src/commonMain/kotlin/us/tractat/kuilt/crdt/EphemeralMap.kt) keeps one
slot per device, and
[`EphemeralMapTracker`](../../kuilt-crdt/src/commonMain/kotlin/us/tractat/kuilt/crdt/EphemeralMapTracker.kt)
times each slot from when *this* device received it. The reader sets the window, not the author. Its
`relayed` channel starts a full window for every entry that advances a slot, however old it is.

That shows up without anyone cheating. `Quilter` never drops a slot, and it sends its whole state to
each new peer. So a newcomer is handed every departed device and shows each one for a full window.

## Future

### Leased presence

Issue: #4390. Folds into a new `presence.md` topic in `Writerside/topics/`, and into § Current above.

#### The idea

Think of a carton of milk passed along a line of people with no watches that agree. The dairy prints
"good for 15 minutes" on it, and that cannot be changed. Each person adds a sticky note: "it has been
out for 4 minutes, counting my 1". Anyone can bin it when the note passes 15.

The print is the signed part. The note is the age.

#### A new type, not an option

**Recommended: a new type, `LeasedPresence`, in a new module `:kuilt-presence`** over `:kuilt-core` and
`:kuilt-identity`. `EphemeralMap` stays as it is. Three things rule out an option:

- `EphemeralMap` lives in `:kuilt-crdt`, which `:kuilt-identity` depends on. It cannot check a
  signature without a dependency cycle.
- Its tracker lets a *lower* counter reopen an expired slot, so a restarted device can return. Here
  that is the replay the ruling forbids.
- It is already on the wire for games, heddle and warp. A new field breaks them for a problem they don't
  have.

An app opens it on a channel of its own:

```kotlin
val presence = LeasedPresence(seam = channel, key = deviceKey, scope = "chess/lobby", …)
presence.publish(row)          // signs a new entry now, and again every lease / 3
presence.live                  // StateFlow<Map<DidKey, ByteArray>>
presence.leave()               // signs a departure
```

The clock and the dispatcher are parameters, as elsewhere in kuilt.

#### What is signed, and what is not

The signed part is a kuilt statement in `:kuilt-identity`, beside the admission proof, in the same
`Layout`. Its tag keeps a presence signature from passing as any other kuilt signature, or an app's.

```
Layout tag "kuilt/presence", version 1, six fields:
  scope (UTF-8) ‖ author key (33 bytes) ‖ counter (8 bytes) ‖ lease in ms (4 bytes) ‖
  kind (1 byte: 1 present, 2 left) ‖ value (empty when left)
then a 64-byte signature
```

That is 139 bytes plus the scope and the value. The author is inside the signed bytes, so an entry
stands alone whoever delivers it. The scope is the app's name for the board, so an entry from one board
means nothing on another.

The age travels beside it, unsigned:

```
version 1 (1 byte) ‖ count (2 bytes) ‖ ( age in ms (4 bytes) ‖ length (2 bytes) ‖ statement ) × count
```

Integers are big-endian. The decoder is strict and never throws. A field out of range is refused in the
type's `init`, so a decoded entry can't skip the check. A snapshot larger than the seam's
`maxPayloadBytes` is split across frames.

#### What a device does with an entry

1. Read both clocks, before anything that waits.
2. Decode it. Drop it if the scope is another board's, or the counter is at or below the highest one
   known for that author.
3. Check the signature. Drop it if it is bad.
4. Record the counter, and set the entry's birth to *arrival − age*. The entry replaces the author's
   older one.
5. It is live while *now − birth* is under the lease. A departure is never live.

An entry that arrives already too old still goes through step 4. It is never shown, but its counter is
spent.

**The first copy's age stands, even when a later copy says older.** Taking the oldest claim would be
nearer the truth among honest devices, but one hostile phone could then erase anyone at will by
claiming a large age. With the first copy, it has to win a race at every heartbeat.

**The timer is keyed on the counter, not on the signature.** ECDSA lets anyone turn one valid signature
into a second valid one. `DidKey.verify` has no check for the twin, and the JDK's provider accepts it. Keyed on bytes, each entry would
get two timers.

#### Merging

The state two devices agree on is *the highest counter for each author, with its entry*. Taking the
higher counter gives the same answer in any order and with repeats, so the lattice laws hold for it.
The birth is a private note beside it. It differs per device and is never merged.

An author that signs two values under one counter breaks this for itself alone. Each device keeps the
copy it saw first until the next entry.

#### Who sends what

| | Sent by | Age on the wire |
|---|---|---|
| **Heartbeat** | the author, by `broadcast`, every third of the lease | 0 |
| **Heartbeat, re-flooded** | `GossipSeam`, at once and unread | still 0; the hop is uncounted transit |
| **Snapshot** | any device, to each peer that newly links to it | *now − birth*, worked out as the frame is encoded |

A snapshot holds only entries that are still live, and departures younger than their lease. So a departed
device is not handed on. A snapshot never changes the timer of an entry the receiver already knows.

Nothing else is needed. There are no acks, digests or resends, because the next heartbeat repairs
any loss within a third of a lease. Warp's capability board and heddle's demand board already work this
way, without a `Quilter`. Crossing several hops needs `GossipSeam` underneath, with
`topology = FullFanout`.

#### Why not over `Quilter`

[`Quilter`](../../kuilt-quilter/src/commonMain/kotlin/us/tractat/kuilt/quilter/Quilter.kt) could carry
this only after three changes to it:

- **Its digest hashes the encoded state.** With ages inside, two converged devices never match, so every
  anti-entropy tick ships a whole state.
- **It merges a frame as soon as it decodes it**, under a lock that cannot suspend. Checking a signature
  suspends, because a browser does it with a promise. So a forged entry with a huge counter would
  push out the real one first.
- **It never drops anything**, so its state grows with every author ever seen.

If it is ever changed to, the ages would work out like this. A delta goes out at age 0. A resent delta
and a whole state are both encoded when sent, so both carry the current age. An out-of-order delta held
back on arrival needs its arrival time kept. A digest must leave ages out.

#### Clocks, and a phone that sleeps

A device measures how long it held an entry as **the larger of two differences: its monotonic clock's
and its own wall clock's**. No two devices compare clocks. Each compares only with itself.

The monotonic clock alone is not enough, because on some targets it stops during sleep:

| Target | `TimeSource.Monotonic` across sleep |
|---|---|
| macOS, native | counts it (measured) |
| iOS | should match macOS, which uses the same clock; not run on a phone |
| JVM on a Mac | **stops** (measured: 18.5 hours behind on a Mac that had slept that long) |
| Android | **stops**: `System.nanoTime` excludes deep sleep |
| Browser | varies; not measured |

The wall clock covers the sleep. If it is set forward, every row goes at once and comes back at the next
heartbeat. If it is set back, the monotonic clock still counts. Both fail together only when an Android
phone's wall clock is set back while it sleeps.

**What still escapes** is a frame waiting in a sleeping phone's socket. It reads as new on waking, so a
phone can show a ghost for up to one lease after it wakes.

#### How long a departed device can read as present

*L* is the signed lease, or the reader's `maxLease` when that is shorter. *T* is when the author signed
its last entry. *U* is the uncounted time: each hop's transit, plus the time `GossipSeam` holds a
frame back for a missing earlier one, 2 s by default for each gap.

| Case | Present until, at the latest |
|---|---|
| Honest relays, no goodbye | **T + L + U** |
| Honest relays, clean `leave` | when the goodbye arrives, or the line above if it never does |
| Dishonest relay, device already holds the last counter | **T + L + U**: a replay does nothing |
| Dishonest relay, device never saw the author | **K × L** after the first replay, at any date |
| Dishonest relay, device forgot the author | the same **K × L**, again after each time it forgets |

*K* is how many entries the relay kept that are above the device's highest known counter. A relay that is
the only path between two halves of a mesh can also hold back the last few entries and drip them out.
That is the K × L row, with K the number held back.

#### Remembering, in bounded memory

A device keeps one number for each author, the highest counter. That covers every earlier entry, so
memory grows with authors and not with heartbeats.

- After an entry expires, its value goes. The key and the counter stay for `forgetAfter`, 1 hour by
  default and at least twice `maxLease`.
- The table holds `maxAuthors`, 1024 by default. When it is full, the longest-expired author goes, but
  only once it is twice `maxLease` past its expiry. If there is none, the *new* author is refused.
  A live author is never pushed out.

So 1024 invented keys can keep newcomers off a board, but cannot erase anyone on it or bring back a
ghost. Stopping that takes deciding who may join, which a board open to strangers does not do.

#### Restarting, leaving and hostile numbers

**The counter is the larger of the last one plus 1, and the author's wall clock in milliseconds.** A
device that lost its counter comes back above its old one, with nothing stored. If its clock was
also set back, others ignore it until its clock catches up or they forget it, at most `forgetAfter` after
its old entry expired. If it hears one of its own old entries, it jumps past that counter at once.

**`leave` signs a departure at the next counter**, with the longest lease the author has used, so the
departure outlives every copy of an earlier entry. The device returns by publishing again.

| Hostile or broken value | What happens |
|---|---|
| Huge lease | cut to the reader's `maxLease`, 60 s by default |
| Zero or negative lease, negative counter | refused at decode |
| Highest possible counter | the author locks out only itself, until it is forgotten |
| Value over `maxValueBytes`, 1 KiB by default | refused before the signature is checked |
| Age larger than the lease | not shown; the counter is spent |

#### Wire compatibility

This is a new frame on a new channel. An older build never opens that channel, and a mux silently
discards a frame for a channel nobody opened. `EphemeralMap`, `Quilter`, gossip frames and the session
`ProtocolVersion` do not change. An app that moves its lobby over runs both boards for a release, or
accepts that old and new builds don't see each other.

#### What would prove this wrong, and the test for each

| It is wrong if… | Test |
|---|---|
| a second copy of an entry extends a row, by age 0 or by the signature's twin | `aReplayNeverRestartsTheTimer`, with a control keyed on bytes that must fail |
| a chain of honest devices shows someone past T + L + U | `departedDeviceGoesWithinOneLease`: a seeded mesh with random delays and links, in virtual time |
| a newcomer gets a full lease for an old entry | `aSnapshotCarriesTheTimeItWasHeld` |
| a snapshot revives an expired row | `anExpiredAuthorIsNotHandedOn` |
| a forged entry moves a counter | `aBadSignatureChangesNothing`, with the highest possible counter |
| sleep is not counted | `heldTimeCountsSleep`: the monotonic clock held still while the wall clock moves, and the reverse |
| merge order changes who is on the board | `anyOrderAnyRepeatsSameBoard`, a property test |
| replay costs more than K × L, or the page understates it | `aRecordingCostsOneLeasePerEntry`, which pins the known gap |
| a full table erases a live author | `aFloodOfKeysRefusesNewcomersOnly` |
| two targets sign different bytes | golden vectors for the statement and the frame, in `commonTest` |
| one signature per heartbeat is too slow on a phone | a measurement in slice 1, before slice 2 starts |

A scratch model of these rules, not committed, held the honest bound in 3,000 random meshes. It put the
720-entry replay at 3 hours.

#### Slices

1. **The statement**: codec, limits and golden vectors in `:kuilt-identity`. Measure the time to sign and
   to check one on a real phone.
2. **The board**: a plain class with no coroutines, holding the steps, the clocks and the memory rules.
3. **`LeasedPresence`**: heartbeats, snapshots and `leave` over a `Seam`, tested on
   `inMemoryGossipMeshOf` as a line, as two joined groups and with a relay that lies.
4. **Docs**: the topic page, the cookbook entry and the `kuilt-primitives` row, and a pointer from
   `EphemeralMapTracker.relayed`.

## Settled — don't reopen

Proposed with this design, and settled when it merges (#4460).

- **An option on `EphemeralMap`.** A dependency cycle, a rule that contradicts its restart rule, and a
  wire change for types that don't need it.
- **Ages inside a `Quilter`'s state.** Digests never match, and forged entries merge before they are
  checked.
- **A deadline on the author's wall clock.** Clocks differ, and a wrong one would hide a live author.
- **Counting hops instead of time.** A hop says nothing about how long the entry waited there.
- **Never handing entries on, so that no age is needed.** It gives the same bounds with less code. But a
  newcomer, or two groups that meet, would see an empty lobby for up to a third of a lease, and the
  ruling asks for ages.
- **Believing the oldest age claimed.** Any one hostile device could then erase anyone.
- **Using the author's own elapsed time to cap a replay.** It would cut K × L to the length of the
  recording. But an author whose clock stops in sleep would look expired for good.
- **An unsigned heartbeat under one signed binding.** Any relay could then invent the next counter
  forever, which is the problem this issue is about.

## Open

1. **May every heartbeat be signed?** The ruling's "each distinct signed entry" needs it: an author has
   to sign a new entry before each lease runs out. That is one signature per device every 5 s, and
   one check per entry on every other device. It replaces a lobby plan that signs once and leaves
   heartbeats unsigned. **Recommended: yes.** If slice 1 finds it too slow, the fallback is to sign once
   the end of a hash chain and reveal one link per heartbeat, which a relay still can't invent. (#4390)
2. **Is the replay to newcomers acceptable?** The fix is an echo: each entry also signs the latest
   counter its author has heard from each other device. A device then knows an entry is newer than its
   own message, so a ghost gets one lease and never K. It makes entries grow with the size of the lobby,
   and it is a second version of the statement. **Recommended: accept the gap for now**, since a ghost
   can't take a seat, and add the echo if ghosts are ever used to annoy people. (#4390)
