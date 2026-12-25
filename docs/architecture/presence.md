# Presence: who is here right now

A nearby lobby lists the people around you. When someone walks away, their row should go within a few
seconds, on every phone, even though most phones only heard about them from another phone.

**The rulings** (Iain, 2026-12-24, #4390):

1. **No ages.** Devices pass live heartbeats on as they arrive, and never hand a newcomer a stored
   list. A newcomer's lobby fills over about a third of a lease.
2. **Replaying a recording to a newcomer is accepted for now**, and stays documented here.
3. **Every heartbeat is signed.** Slice 1 times signing and checking on a real phone before slice 2
   starts. If that is too slow, the fallback is a hash chain.

Nothing here is built yet. The design is [§ Future](#leased-presence).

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

The tests in [§ Future](#leased-presence) will enforce these. Until they exist, nothing does.

1. **A device starts one timer for each author's counter value**, when it first arrives. No later copy
   moves it, whatever signature it carries.
2. **A device's highest counter for an author only rises while it is remembered.** An entry at or below
   it is ignored.
3. **Nothing is believed before its signature is checked.** A forged entry moves no counter and starts
   no timer.
4. **A device sends its own entries, and passes on others' only as they arrive.** It never sends an
   entry because it remembers it.
5. **A timer counts the device's own sleep**, and the time spent checking the signature.

## Current design

[`EphemeralMap`](../../kuilt-crdt/src/commonMain/kotlin/us/tractat/kuilt/crdt/EphemeralMap.kt) keeps one
slot per device, and
[`EphemeralMapTracker`](../../kuilt-crdt/src/commonMain/kotlin/us/tractat/kuilt/crdt/EphemeralMapTracker.kt)
times each slot from when *this* device received it. The reader sets the window, not the author. Its
`relayed` channel starts a full window for every entry that advances a slot, however old it is.

`Quilter` never drops a slot, and it sends its whole state to each new peer. So a newcomer is handed
every departed device and shows each for a full window, with nobody cheating.

## Future

### Leased presence

Issue: #4390. Folds into a new `presence.md` topic in `Writerside/topics/`, and into § Current above.

#### A new type, in a new module

**`LeasedPresence`, in `:kuilt-presence`**, over `:kuilt-core` and `:kuilt-identity`. An app opens one
over a channel of its own, with its `DeviceKey`, a lease and a scope name such as `chess/lobby`:

| Member | What it does |
|---|---|
| `publish(value)` | signs a new entry now, and again every third of the lease |
| `live` | a `StateFlow` of who is present, by author key |
| `leave()` | signs a departure |

The clocks and the dispatcher are parameters, as elsewhere in kuilt.

The type is small, but no module fits it. `:kuilt-identity` has no network, and `:kuilt-gossip` has no
keys. `:kuilt-session` has both, but its roster means *admitted*, which presence must never be mistaken
for, and it brings rooms and `Quilter`, which presence doesn't use.

#### What is signed

The frame is one kuilt statement and nothing else. It sits in `:kuilt-identity` beside the admission
proof, because the byte layout they share (`Layout`) is internal there. **Every byte is signed except the
signature.**

```
Layout tag "kuilt/presence", version 1, five fields:
  scope (UTF-8) ‖ author key (33 bytes) ‖ counter (8 bytes) ‖ lease in ms (4 bytes) ‖ value
then a 64-byte signature
```

That is 136 bytes plus the scope and the value. Integers are big-endian. Each part earns its place:

| Part | Without it |
|---|---|
| tag, version | the signature could pass as another kuilt statement, and there is no room for a version 2 |
| scope | a heartbeat from one board could be replayed on another |
| author key | a reader has no key to check with. Signing it ties the signature to that one key |
| counter | nothing tells a new heartbeat from a repeat |
| lease | a relay could stretch it, or every app would share one |
| value | a relay could rewrite the row |

A lease of 0 means *left*, and then the value is empty. So a departure needs no field of its own.

The decoder is strict and never throws. Ranges are checked in the type's `init`, so decoding can't skip
them.

#### What a device does with an entry

1. Read both clocks as the frame arrives, then queue it. The queue is bounded and drops its oldest
   frame. It must never make the seam wait: `GossipSeam` delivers a frame before it passes it on, so a
   slow reader would stop the relay.
2. Decode it. Drop it if the scope is another board's, or the counter is at or below the highest one
   known for that author.
3. Check the signature. Drop it if it is bad.
4. Record the counter and the arrival time. The entry replaces the author's older one.
5. It is live until the lease has passed since it arrived.

**The timer is keyed on the counter, not on the signature.** ECDSA lets anyone turn one valid signature
into a second valid one. `DidKey.verify` has no check for the twin, and the JDK's provider accepts it.
Keyed on bytes, each entry would get two timers.

#### How a heartbeat travels

The author calls `broadcast` every third of the lease, and
[`GossipSeam`](../../kuilt-gossip/src/commonMain/kotlin/us/tractat/kuilt/gossip/GossipSeam.kt) floods it
to every link, hop by hop. There are no acks, digests or resends. A row survives one lost heartbeat, and
not two in a row.

**`GossipSeam` keeps no list to hand a newcomer.** It passes each frame on once, to the neighbours it has
at that moment, and never again when a link comes up. Two delays blur that:

- **A backlog acts like a short list.** Frames that queued while a relay slept or stalled go to whoever
  is linked when it wakes. A newcomer among them can show a departed device for one lease.
- **A newcomer holds each author's first frame for up to 2 s**, waiting for earlier ones that will never
  come (#2916). The same hold follows every lost frame. So a lobby fills in *a third of a lease plus up
  to 2 s*, and a lease of 6 s or less flickers after one loss.

Three more limits of `GossipSeam` matter more here, because presence has nothing else to repair them.
They are [question 1](#open).

#### How long a departed device can read as present

*L* is the signed lease, or the reader's `maxLease` when that is shorter. *T* is when the author signed
its last heartbeat. *U* is the time no timer sees: transit on each hop, any wait in a relay's queues or
behind a slow neighbour, the 2 s hold at the reader for each missing frame, and a wait in the reader's
own socket while it sleeps.

| Case | Present until, at the latest |
|---|---|
| Honest relays | **T + L + U**, or when a `leave` arrives |
| Dishonest relay, device already holds the last counter | **T + L + U**: a replay does nothing |
| Dishonest relay, device never heard the author, or forgot it | **K × L** after the first replay, at any date |

*K* is how many entries the relay kept that are above the device's highest known counter. A relay that is
the only path between two halves of a mesh can also hold back the last few entries and drip them out.
That is the K × L row, with K the number held back.

#### Leaving

`leave` signs one departure at the next counter and broadcasts it once. **It is not repeated.** A peer
that misses it drops the row when the last lease runs out, as when a phone dies.

A device remembers only the departure's counter, like any other. That stops an older heartbeat, still on a
slower path, from bringing the row back. The author returns by publishing again.

#### Clocks, and a phone that sleeps

Time since arrival is **the larger of two differences: the monotonic clock's and the wall clock's**. Each
device compares only with itself.

The monotonic clock alone is not enough: it stops in deep sleep on Android, and on a Mac's JVM (measured).
Native macOS counts sleep (measured). iOS should too, but neither it nor a browser was measured.

A wall clock set forward clears every row until the next heartbeat. One set back does harm only while
the monotonic clock is stopped too.

#### Remembering, in bounded memory

A device keeps one number for each author, the highest counter. So memory grows with authors and not
with heartbeats.

- After an entry expires, its value goes. The key and the counter stay for `forgetAfter`, 1 hour by
  default and at least twice `maxLease`.
- The table holds `maxAuthors`, 1024 by default. When it is full, the longest-expired author goes, but
  only once it is twice `maxLease` past its expiry. If there is none, the *new* author is refused.

So 1024 invented keys can keep newcomers off a board, but can't push out anyone live or bring back a
ghost. A board open to strangers can't stop that.

#### Restarting, and hostile numbers

**The counter is the larger of the last one plus 1, and the author's wall clock in milliseconds.** A
device that lost its counter comes back above its old one, with nothing stored. If its clock was
also set back, others ignore it until its clock catches up or they forget it. If it hears one of its own
old entries, it jumps past that counter at once.

| Hostile or broken value | What happens |
|---|---|
| Huge lease | cut to the reader's `maxLease`, 60 s by default |
| Negative lease or counter, or a value with a lease of 0 | refused at decode |
| Highest possible counter | the author locks out only itself, until it is forgotten |
| Value over `maxValueBytes`, 1 KiB by default | refused before the signature is checked |

#### Wire compatibility

This is a new frame on a new channel, and a mux silently discards a frame for a channel nobody opened.
No existing frame changes, nor does the session `ProtocolVersion`. An app that moves its lobby over runs
both boards for a release, or accepts that old and new builds don't see each other.

#### What would prove this wrong, and the test for each

| It is wrong if… | Test |
|---|---|
| a second copy extends a row, as sent or with the signature's twin | `aReplayNeverRestartsTheTimer`, with a control keyed on bytes that must fail |
| honest devices show someone past T + L + U | `departedDeviceGoesWithinOneLease`: a seeded mesh with random delays, in virtual time |
| a newcomer hears of someone who already left | `aNewcomerHearsOnlyLiveAuthors`, with a stalled relay as the known exception |
| a late heartbeat undoes a departure | `aDepartureOutlastsOlderHeartbeats` |
| a forged entry moves a counter | `aBadSignatureChangesNothing`, with the highest possible counter |
| sleep is not counted | `timersCountSleep`: each clock held still in turn while the other moves |
| a slow signature check stops the relay | `aSlowCheckNeverStallsTheSeam` |
| replay costs more than K × L | `aRecordingCostsOneLeasePerEntry`, which pins the known gap |
| a full table erases a live author | `aFloodOfKeysRefusesNewcomersOnly` |
| two targets sign different bytes | golden vectors for the statement, in `commonTest` |

#### Slices

1. **The statement**: codec, limits and golden vectors in `:kuilt-identity`. **Before it merges**, time
   signing and checking on a real phone, and post the numbers on #4390. The format freezes at that merge,
   and a hash chain would sign other fields: the chain's end once, then one link revealed per heartbeat.
   For scale, 20 devices at a 15 s lease cost each phone one signature every 5 s and about 4 checks a
   second.
2. **The board**: a plain class with no coroutines, holding the steps, the clocks and the memory rules.
3. **`LeasedPresence`**: heartbeats and `leave` over a `Seam`, tested on `inMemoryGossipMeshOf` as a
   line, as two joined groups and with a relay that lies. Needs [question 1](#open) answered.
4. **Docs**: the topic page, the cookbook entry and the `kuilt-primitives` row, and a pointer from
   `EphemeralMapTracker.relayed`.

## Settled — don't reopen

Ruled on #4390, or proposed here and settled when this merges (#4460).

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

## Open

1. **Who passes a heartbeat on: `GossipSeam`, or `LeasedPresence` itself?** (#4390) Reading the code
   turned up three ways `GossipSeam` can hide a device that is present:
   - **Anyone can mute anyone.** Its frame header is unsigned. One forged frame that names your peer id
     and the highest sequence number makes every device that gets it ignore your real frames for good.
   - **A neighbour that goes quiet for 15 s is cut off** until its link drops and returns, even if it
     wakes a second later (#3685). Its lobby can empty and stay empty.
   - **A device that restarts under the same peer id is ignored** until it passes its old frame count
     (#2906).

   | Option | For | Against |
   |---|---|---|
   | **A. Keep `GossipSeam`, and fix those** | presence stays smallest, and every gossip user gains | muting needs a signed header or a new rule, so gossip's own wire changes; the 2 s hold stays until #2916 |
   | **B. `LeasedPresence` floods** | an entry that raises a counter goes, unchanged, to every link but the one it came from. The counter already stops loops, so all three go, with the 2 s hold. A forgery travels one hop | each hop waits for a signature check, and there is a second flooder to maintain |

   **Recommended: B.** It also meets ruling 1, and the statement is the same either way, so slices 1 and 2
   can start now. Changing later would split old builds from new, so slice 3 needs the answer.
