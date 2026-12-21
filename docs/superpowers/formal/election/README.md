# A model of the election handshake (TLA+)

Three phones are in a lobby. They agree on a host, the host says "go", and the other two join its
game. For a moment in between, each phone stops listening as a lobby and starts listening as a room.
A message that lands in that moment can vanish, and then a player is never let in (#4331).

Tests missed that, because the bad timing is rare. This model tries every timing. It checks the
order `main` had then, the fix in #4333, and the single reader of #4334, which `main` has had since
#4337. Its design is in [`session.md`](../../../architecture/session.md).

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
  key first. #4334 goes on answering until `Commit` is out, or for 10 seconds if it stalls.
- **An old host goes on losing the `Hello`**, whatever its members run. An old *member* is fine with a
  new host, until that host leaves and the old member becomes the host.
- **The room has to open at once.** #4334's reader holds nothing, so a frame that comes before the room
  opens is gone. Open either room one step late, after the frame that brings its first visitor, and a
  member is never let in.
- **Open: two hosts can each list the same member** (#4339). It takes a phone that goes offline and comes
  back. #4333 and #4334 both have it, and so did the old order.
  See [below](#one-member-on-two-hosts-lists).
- **Open: a device that joins directly while the others elect** can lose its `Hello`, or stop the election.
  See [below](#joining-directly-during-the-election).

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
run. It is 62 checks and took about 20 minutes on two workers of a heavily loaded laptop. `VARIANTS="oldOrder newOrder"`
limits it to those variants, and `MAX_FAULTS=2` searches deeper.

## What it models

- **Three peers.** Peer 1 has the lowest id, so it is elected. If it goes, peer 2 takes over. The
  `directJoiner…` variants make the last peer a device with no lobby, which arrives at any moment.
- **Six kinds of frame**: `Freeze`, `FreezeAck`, `Commit`, `Reopen`, `Hello`, `Challenge`. One sender's frames
  arrive in order. Frames from different senders can arrive in any order.
- **A lobby's reader takes a frame in one step and acts on it in the next.** So it can lose a frame in
  two ways: it takes a room's frame and drops it, or it is cancelled with one in hand. `Losses` turns
  each on and off.
- **The one reader of #4334** is not cancelled during an election, and holds nothing. A frame goes to the lobby until the
  room opens, and to the room from then on. The host's room opens before `Commit` goes out, and a member's
  before its `Hello` does.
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
| `oneReader` | #4334, `main` since #4337: the new order with one reader |
| `brokenLateOpen` | broken on purpose: #4334, but a member's room opens a step after its `Hello` |
| `oneReaderOldOrder` | broken on purpose: #4334, but the host's room opens after its `Commit`s |
| `brokenAckAnyone` | broken on purpose: a member acknowledges any host, not only the one it elects |
| `directJoiner`, `directJoinerTwoMembers` | #4334, and a device that joins directly, beside one elected member or two |
| `oldHost…`, `…OldMember`, `oldMemberPromoted` | old and new builds together |
| `offline…` | a phone goes offline and comes back |

### Properties

| Property | Says |
|---|---|
| `OneHost` | safety: no two open rooms list the same member |
| `Admitted` | liveness: a member that reads a host's `Commit` is admitted by that host |
| `NoneGivesUpOnALiveHost` | no member gives up on a host that is about to send it `Commit` |
| `DirectAdmitted` | liveness: once there is a host, a direct joiner that has said `Hello` is admitted |
| `DirectAdmittedUnlessDropped` | the same, unless a lobby dropped that `Hello` |

`Admitted` is a little stronger than #4335 asked. It excuses a member only if that member or its host
left, the link between them was cut, or an old host's `start()` ended with no room after `Commit`. The
*other* member leaving is no excuse. Neither is a first `start()` that failed before a good one.

The `Reach…` checks guard against a pass that means nothing. Each says that an interesting state never
happens, so **a violation is the result we want**. Three hold, and say why a fix works. Under #4333 and
#4334 no `Hello` arrives before the host's room is open (`ReachHelloBeforeRoom`). Under #4334 no `Challenge`
arrives before the member's room is open (`ReachChallengeBeforeRoom`).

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
| `oneReader` | pass | pass | pass | 54,184 |
| `brokenLateOpen` (no faults) | – | **FAIL** | – | 343 |
| `oneReaderOldOrder` | – | **FAIL** | – | 64,604 |
| `brokenAckAnyone` | **FAIL** | – | – | 47,444 * |
| `oldHostNewOrderMember` (no faults) | pass | **FAIL** | – | 967 |
| `oldHostOneReaderMember` (no faults) | pass | **FAIL** | – | 350 |
| `newOrderHostOldMember` | pass | pass | – | 2,899 |
| `oneReaderHostOldMember` | pass | pass | – | 1,754 |
| `oldMemberPromoted` | pass | **FAIL** | – | 6,132 |
| `directJoiner` (no faults) | pass | pass | – | 3,607 |
| `directJoinerTwoMembers` (no faults) | pass | pass † | – | 259,196 |
| `offlineOldOrder` | **FAIL** | – | – | 4,132,289 * |
| `offlineNewOrder` | **FAIL** | – | – | 3,380,125 * |
| `offlineOneReader` | **FAIL** | – | – | 641,342 * |
| `offlineHelloToHost` | pass | – | – | 687,950 |

\* TLC stopped here, at the counterexample. These counts, and the order of steps in a trace, move a
little from run to run. The others are the whole state space. `directJoiner` also fails `DirectAdmitted` and
passes `DirectAdmittedUnlessDropped`. Every `Reach…` check gave the verdict in
`election.expected`.

† Run once, in under 6 minutes, and left out of the matrix to keep it short. The variant's own config runs it.

With two faults in a run (`MAX_FAULTS=2`), `oneReader` still passes all three properties, over 1,234,997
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

### One member on two hosts' lists

`offlineOneReader` finds this in 30 steps. `offlineOldOrder` and `offlineNewOrder` find it in 38. The extra
steps are only the model's, which spells out how a lobby's reader takes a frame and stops:

1. Peer 1 goes offline. Peers 2 and 3 see it go, so peer 2 is now the host, and starts.
2. Peer 1 comes back. Its link to peer 3 is seen first. Peer 1 starts too, and freezes a lobby of
   1 and 3. Peer 2 has not seen it return.
3. Peer 3 acknowledges peer 2. Then it sees peer 1, which it now elects, and acknowledges it as well.
4. Each host now has every acknowledgement it asked for, so each opens a room.
5. Peer 3 reads peer 1's `Commit` and broadcasts its `Hello`, which reaches both. Both rooms challenge it,
   it answers both, and both admit it.

**The member itself plays in one room.** It settles on the first host whose `Welcome` it takes, and ignores
the other's. Nobody tells the other host, so it goes on listing a player who isn't there. The first
`Welcome` may come from the wrong host. `Welcome` is not in the model, so that part comes from the code.

#4334 first held a `Hello` until the room opened, so one that reached peer 2 early still counted. Now a
`Hello` that comes before peer 2's room opens is dropped, and peer 2 never lists the member. That closes one
order of events, and the finding needs no more steps than before: peer 2's room opens first, and then the
`Hello` lands.

**An acknowledgement is a promise a member can make twice.** `host-election-design.md` says a decided
round proves that every member had the same host *when it acknowledged*. That is true, and it is not enough.

This was checked against the code by reading it, not by running it. `SeamRoom.sendHello` broadcasts, and
`answerChallenge` answers any sender whose challenge names the latest `Hello`.

`offlineHelloToHost` tries a fix: send `Hello` only to the host whose `Commit` was read. It passes. Two rooms
still open. #4339 has the choices, and none is decided.

### Joining directly during the election

A device can join with no lobby: it opens its room and says `Hello`, once. `directJoiner` lets one arrive at
any moment while a host and a member elect. No fault is needed for what follows.

- **The lobby can drop its `Hello`.** A lobby has no use for one, and the host's room isn't open yet. The
  joiner waits until its admission times out.
- **That is the only way to lose it.** `DirectAdmittedUnlessDropped` passes. Once the room is open, even
  while `Commit` is still going out, the `Hello` is answered.
- **The gap starts before the last `FreezeAck`.** After that `FreezeAck` nothing stops the round, so a `Hello`
  that comes before the room opens is lost (`ReachDirectLostLate`). But it can also be lost earlier in the
  round (`ReachDirectLostEarly`). The joiner's arrival should abort the round, and the last `FreezeAck` can
  get in first. If the host always acted on an arrival before it read another frame, only the late gap
  would be left. That was tried in a scratch copy.
- **A joiner that arrives sooner ends the election** (`ReachDirectEndsElection`). The host's next `Freeze`
  waits for everyone in `Seam.peers`, the joiner included. A room never sends a `FreezeAck`, and doesn't answer
  the lobby's pings. So the round can't finish, and after about 6 seconds the host's lobby gives up.

The last one is built into the model from reading `awaitUnanimousAck`, `membersLostSignal` and
`SeamRoom.dispatchIncoming`. None of this has been run in Kotlin.

The elected members are not hurt by a lost `Hello`: `Admitted` passes in both variants. The joiner here has
the highest id. One with the lowest would be elected by lobbies that it can't answer, which is not modelled.

## What it leaves out

- **Time.** A timeout can fire at any moment, and nothing has a length. So an old host whose key
  read outlasts a member's 30-second admission timeout is not covered.
- **A `Commit` already on its way.** A member never gives up while one is in the queue. And a broadcast
  always ends: one that outlasts its 10 seconds, or that a member never gets, is not covered. In the code
  the host then keeps its room and its lobby stops answering, so a member that was never sent `Commit`
  hears nothing and gives up.
- **`Proof` and `Welcome`.** A member counts as admitted once its room reads the `Challenge` from a
  host that is still there. Both rooms are reading by then, so no reader changes after it.
- **Frames lost by the network.** Only a reader loses a frame, except when a phone goes offline.
- **A resume**, #4334's other half. While a joiner's room waits for its host after a lost link, the reader
  gives up a delivery that has been held too long. That happens only after admission, where the model ends.
- **A member that stops waiting for its room.** Its `awaitRoom()` can be cancelled, or its room can fail to
  open.
- **Late lobbies, priorities, and a host alone.** Every lobby is there from the start, every priority
  is 0, and nobody hosts an empty room.
- **A direct joiner with faults**, or one whose `Hello` goes out before it can reach the host. The code
  sends it as soon as the fabric is ready, and the model waits until the joiner sees everyone.
- **The stretch when the lobby and the room both hear a frame.** Once its round is won, a lobby acts on
  nothing but pings, so the model stops giving it frames when the room opens. The code gives them to both,
  the lobby first.
- **Starting over.** A member whose election collapsed stops there. The app would make a new lobby.
- **The code itself.** The model follows a reading of the code: `SeamElectionLobby` and `SeamRoom` as #4333
  merged them (fd91d0e736), and the one reader as #4337 merged it (1fabf91470). That last one was compared with the
  model action by action on 2026-12-16. Nothing checks that the two still match.

When the protocol changes, change the model in the same pull request and run the matrix.
