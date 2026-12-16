# A model of the election handshake (TLA+)

Three phones are in a lobby. They agree on a host, the host says "go", and the other two join its
game. For a moment in between, each phone stops listening as a lobby and starts listening as a room.
A message that lands in that moment can vanish, and then a player is never let in (#4331).

Tests missed that, because the bad timing is rare. This model tries every timing. It checks `main`'s
old order, the fix in #4333, and the single reader of #4334 (its design is
[`session.md`](../../../architecture/session.md), its code #4337).

`Election.tla` is a TLA+ model checked by TLC. Gradle never builds it and CI never runs it. It
searches everything within the limits below, and proves nothing beyond them. The tests stay the
gate, because only they run the shipped code.

## What it found

- **It sees #4331.** Under the old order a member's only `Hello` is lost, once for each way of losing
  it, with no fault at all. Take both ways away and the old order passes, so nothing else is wrong
  with it.
- **#4333 and #4334 both fix that.** Every member that reads `Commit` is admitted.
- **#4333 can still lose a member to a slow link.** Its room is open before `Commit` goes out, and a room
  answers heartbeats only from players it has let in. So if `Commit` stalls, a member hears nothing for
  about 6 seconds and gives up. As #4333 first was, a slow device-key read did the same; it now reads the
  key first. #4334 goes on answering until `Commit` is out.
- **An old host goes on losing the `Hello`**, whatever its members run. An old *member* is fine with a
  new host, until that host leaves and the old member becomes the host.
- **Open: a member can end up in two rooms.** It takes a phone that goes offline and comes back. `main`,
  #4333 and #4334 all have it. See [below](#one-member-in-two-rooms).

## Running it

Nothing is installed. Download the pinned TLA+ tools into scratch and run the script:

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/election/run-tlc.sh oldOrder   # one variant, every property at once
docs/superpowers/formal/election/run-tlc.sh --matrix   # every row of election.expected, one at a time
```

The matrix compares each verdict with `election.expected`, and exits 1 if one differs. **A failure
that stops failing is a difference too.** So a change that makes the model blind to #4331 fails the
run. It is 51 checks and took about 11 minutes on two workers of a busy laptop. `VARIANTS="oldOrder newOrder"`
limits it to those variants, and `MAX_FAULTS=2` searches deeper.

## What it models

- **Three peers.** Peer 1 has the lowest id, so it is elected. If it goes, peer 2 takes over.
- **Six kinds of frame**: `Freeze`, `FreezeAck`, `Commit`, `Reopen`, `Hello`, `Challenge`. One sender's frames
  arrive in order. Frames from different senders can arrive in any order.
- **A lobby's reader takes a frame in one step and acts on it in the next.** So it can lose a frame in
  two ways: it takes a room's frame and drops it, or it is cancelled with one in hand. `Losses` turns
  each on and off.
- **The one reader of #4334** is never cancelled. It holds the newest admission frame from each sender
  until the room opens, and forgets it if the sender leaves.
- **Slow steps.** A device-key read or a `Commit` broadcast can take any time, and a member's heartbeat can
  give up during one if nobody answers it.
- **Faults**, each at any moment: a freeze or commit timeout, a cancelled `start()`, a room that fails
  to open, a peer that leaves, a link that is cut, a phone that goes offline. A run has at most one,
  unless `MAX_FAULTS` says more. Each peer notices that another has gone in its own time.

### Variants

Each has a config, `Election-<variant>.cfg`, and a one-line description at the top of it.

| Variants | What they are |
|---|---|
| `oldOrder` | `main` before #4333: `Commit`, then the reader swap, then the room opens |
| `oldOrderDropped`, `oldOrderCancelled` | the same, with only one way to lose a frame, and no faults |
| `oldOrderLossless` | the same, with neither way: the control |
| `newOrder` | #4333: the key read, the round, the reader swap, then the room opens, then `Commit` |
| `newOrderLateKey` | #4333 as it first was, at 8a002e42da: the key is read after the swap |
| `oneReader` | #4334: the new order with one reader |
| `oneReaderOldOrder` | one reader with the old order |
| `brokenNoHold`, `brokenAckAnyone` | broken on purpose, to show that each property can fail |
| `oldHost…`, `…OldMember`, `oldMemberPromoted` | old and new builds together |
| `offline…` | a phone goes offline and comes back |

### Properties

| Property | Says |
|---|---|
| `OneHost` | safety: no member is in two open rooms at once |
| `Admitted` | liveness: a member that reads a host's `Commit` is admitted by that host |
| `NoneGivesUpOnALiveHost` | no member gives up on a host that is about to send it `Commit` |

`Admitted` is a little stronger than #4335 asked. It excuses a member only if that member or its host
left, the link between them was cut, or an old host's `start()` ended with no room after `Commit`. The
*other* member leaving is no excuse. Neither is a first `start()` that failed before a good one.

The `Reach…` checks guard against a pass that means nothing. Each says that an interesting state never
happens, so **a violation is the result we want**. The exception is `newOrder ReachHelloBeforeRoom`,
which holds: under #4333 no `Hello` arrives before the room is open, and that is why it works.

### What liveness assumes

`Admitted` says something happens *in the end*, so it needs to know what is sure to happen. The model
assumes only what the code does without being asked (weak fairness):

- **A reader with a frame waiting reads it, and acts on it.** It is a running coroutine.
- **A step a call has reached is taken**: stopping the lobby's reader, opening the room, sending each
  `Commit`, saying `Hello`, starting a new round after the roster changes.
- **A device-key read ends.** One that never did would hold `start()` for ever under any design. One
  that fails is a fault, modelled separately.

It assumes nothing about faults, timeouts, a heartbeat giving up, when a peer is noticed to have gone,
when a member acknowledges, or whether anybody taps Start.

## Results (2026-12-15, TLC 2.19 from tla2tools v1.7.4)

At most one fault in a run. `FAIL` is a counterexample, and every one here is expected. `–` was not run.

| Variant | `OneHost` | `Admitted` | `NoneGivesUp…` | Distinct states |
|---|---|---|---|---|
| `oldOrder` | pass | **FAIL** | pass | 202,699 |
| `oldOrderDropped` (no faults) | – | **FAIL** | – | 967 |
| `oldOrderCancelled` (no faults) | – | **FAIL** | – | 798 |
| `oldOrderLossless` | – | pass | – | 172,113 |
| `newOrder` | pass | pass | **FAIL** | 144,909 |
| `newOrderLateKey` | pass | pass | **FAIL** | 136,565 |
| `oneReader` | pass | pass | pass | 78,659 |
| `oneReaderOldOrder` | – | pass | – | 98,023 |
| `brokenNoHold` (no faults) | – | **FAIL** | – | 343 |
| `brokenAckAnyone` | **FAIL** | – | – | 57,998 * |
| `oldHostNewOrderMember` (no faults) | pass | **FAIL** | – | 967 |
| `oldHostOneReaderMember` (no faults) | pass | **FAIL** | – | 747 |
| `newOrderHostOldMember` | pass | pass | – | 2,899 |
| `oneReaderHostOldMember` | pass | pass | – | 1,754 |
| `oldMemberPromoted` | pass | **FAIL** | – | 6,132 |
| `offlineOldOrder` | **FAIL** | – | – | 4,248,040 * |
| `offlineNewOrder` | **FAIL** | – | – | 3,379,921 * |
| `offlineOneReader` | **FAIL** | – | – | 745,969 * |
| `offlineHelloToHost` | pass | – | – | 722,450 |

\* TLC stopped here, at the counterexample. These counts, and the order of steps in a trace, move a
little from run to run. The others are the whole state space. Every `Reach…` check gave the verdict in
`election.expected`.

With two faults in a run (`MAX_FAULTS=2`), `oneReader` still passes all three properties, over 1,505,355
states. `newOrder` passes `OneHost`, over 3,828,406. Its `Admitted` was not run that deep, and neither were
the other variants.

### The two ways #4331 loses the Hello

Both traces start the same way. The host freezes, both members acknowledge, and the host sends both a
`Commit`. Its lobby is still reading. Member 2 reads `Commit`, stops its lobby's reader and says `Hello`.

- **`oldOrderDropped`:** the host's lobby takes the `Hello` and drops it, because it is no lobby frame.
  Then the reader stops and the room opens.
- **`oldOrderCancelled`:** the host's lobby takes the `Hello`, and is cancelled with it in hand. Then the
  room opens.

Either way the host is hosting, the member's room is reading, every queue is empty, and nothing more can
happen. In the app, the member waits until its admission times out. These are the two ways #4331 reports.

### Giving up on a live host

Two silences can last longer than a member's heartbeat, which gives up after about 6 seconds
(`LOBBY_HEARTBEAT`). In both, every member has acknowledged and the host has not sent `Commit`.

- **The key read (`newOrderLateKey`).** The host stops its lobby's reader, then reads its device key.
  Nobody answers the members' pings, and the room opens without them. #4333 now reads the key before the
  round, while the lobby still answers.
- **The `Commit` broadcast (`newOrder`).** The room is open, and answers pings only from a member it has
  admitted. If the broadcast stalls on a link, the members still waiting give up. #4333 allows it 10
  seconds.

Both need no fault, only a slow step. The old order has neither: `Commit` goes out while the lobby is still
answering. #4334 has neither, because its lobby answers pings until the broadcast has ended.

### One member in two rooms

`offlineOneReader` finds this in 30 states. `offlineOldOrder` and `offlineNewOrder` find it too, in 38:

1. Peer 1 goes offline. Peers 2 and 3 see it go, so peer 2 is now the host, and starts.
2. Peer 1 comes back. Its link to peer 3 is seen first. Peer 1 starts too, and freezes a lobby of
   1 and 3. Peer 2 has not seen it return.
3. Peer 3 acknowledges peer 2. Then it sees peer 1, which it now elects, and acknowledges it as well.
4. Each host now has every acknowledgement it asked for, so each opens a room.
5. Peer 3 reads peer 1's `Commit` and broadcasts its `Hello`, which reaches both. Both rooms challenge it,
   it answers both, and both admit it.

In the one reader's trace, the `Hello` reaches peer 2 while it is still a lobby, and is held for the room.
With swapped readers it has to land later, after peer 2's lobby has stopped reading. So #4334 does not
cause this, but it widens the window.

**An acknowledgement is a promise a member can make twice.** `host-election-design.md` says a decided
round proves that every member had the same host *when it acknowledged*. That is true, and it is not enough.

This was checked against the code by reading it, not by running it. `SeamRoom.sendHello` broadcasts, and
`answerChallenge` answers any sender whose challenge names the latest `Hello`. The member then follows
whichever host's `Welcome` comes first, so it can also follow the wrong one.

`offlineHelloToHost` tries a fix: send `Hello` only to the host whose `Commit` was read. It passes. The
design doc lists a related idea, `adopt(expectedHost)`, as a follow-up. Neither is decided.

## What it leaves out

- **Time.** A timeout can fire at any moment, and nothing has a length. So an old host whose key
  read outlasts a member's 30-second admission timeout is not covered.
- **A `Commit` already on its way.** A member never gives up while one is in the queue. And a broadcast
  always ends: one that outlasts its 10 seconds, or that a member never gets, is not covered.
- **`Proof` and `Welcome`.** A member counts as admitted once its room reads the `Challenge` from a
  host that is still there. Both rooms are reading by then, so no reader changes after it.
- **Frames lost by the network.** Only a reader loses a frame, except when a phone goes offline.
- **A room's reader that restarts on resume**, #4334's other half.
- **Late joiners, priorities, and a host alone.** Three peers are there from the start, every priority
  is 0, and nobody hosts an empty room.
- **The cap of 64 unknown senders** on held frames in #4334. There are only two senders.
- **Starting over.** A member whose election collapsed stops there. The app would make a new lobby.
- **The code itself.** The model follows a reading of `SeamElectionLobby`, `SeamRoom` and `SeamReader`, as of
  #4333 at 94d68c5c92 and #4337 at eea06f5c0b. Nothing checks that it still matches them.

When the protocol changes, change the model in the same pull request and run the matrix.
