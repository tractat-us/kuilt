# A model of a seat held for somebody's agent (TLA+)

Ana tells her assistant it may act for her. The assistant joins a room, shows the host what Ana
signed, and the room lists it as Ana's. Then its link drops and it comes back. Or it comes back under a
new id, or on the pass the host gave it, or after the host restarted. Meanwhile Ana may have changed her
mind.

Each way back is a separate path in the code, and each has to ask the same question: is this still
Ana's assistant, as the host's policy agreed to? Two reviews of #4449 each found a path that did not
ask. This model tries every path in every order, so the next one is found by a machine.

`DelegatedSeat.tla` is a TLA+ model checked by TLC. Gradle never builds it and CI never runs it. It
searches everything within the limits below, and proves nothing beyond them. `RoomDelegationTest`
stays the gate, because only it runs the shipped code.

## What it found

- **The rules that matter hold in #4449 as built** (69c17fd41a), at every scope tried. No seat and no
  pass names a person the policy did not agree to. No seat is given, restored or taken over on a
  delegation the host knows is dead, or on another one than the agent shows. The agent's own seat never
  outlives a return without its delegation.
- **It sees every hole the two reviews found.** Each fix has a switch that takes it out again, and each
  switch turns a check red: ten holes, ten counterexamples. So a later change that reopens one fails
  the matrix.
- **A seat under another id is given up only on a best effort.** Round 2 gives up the key's
  *partitioned* seats under other ids that name a person the agent no longer shows. Two orders get past
  it. In both, the seat was connected when the host last looked, and dropped afterwards:
  - the host holds a reconnect-window answer for another seat of the key, and skips the release so as
    not to lose that answer (the exception round 2's author reported). It takes less than two
    delegations: one agent seat and one plain seat of the same key are enough;
  - the policy runs out or throws, or the pin fails. The exchange ends there, with no further look at
    the seats.

  Neither is worse than what the design already accepts: a connected seat is never given up
  (Decided 12), and may drop a moment after the exchange ends, which leaves the same seat in the same
  state. So "given up at once" is true of the claimed id, and a tidy-up for every other.
- **A revocation the host is told of before it holds the person is lost** (#4458). In the model that
  window stays open until the pin is written, a little after the policy says yes. The code has since
  closed part of it, which the model does not follow: see *What it does not cover*.

## The invariants

A *basis* is what a seat or pass was vetted on: a person and the scopes they delegated, or nothing for
an agent let in as itself.

| | Invariant | Where it comes from | Check |
|---|---|---|---|
| I1 | A seat's basis is one the policy said yes to for this key | the ruling | `SeatsVetted` |
| I2 | A seat is given, restored or taken over only on the basis the agent shows in that exchange | the ruling ("the same person"); scopes are #4449's call | `SeatNotAsShown` |
| I3 | ...and only while the host holds that delegation good, read in the step that seats | the spec (F5: checked under the deciding lock) | `SeatedOnDeadDelegation` |
| I4 | When an exchange that proved the key ends, the seat under the id it claimed does not name a person on another basis | review round 1 | `StaleNameOwnId` |
| I4b | ...nor does a partitioned seat of the key under another id | review round 2. **Does not hold**, see above | `StaleNamePartitioned`, `StaleNameLeftUnsettled` |
| I4c | ...nor a connected one | mine, to mark the edge. **Not wanted**: Decided 12 | `StaleNameConnected` |
| I5 | A pass's basis is one the policy said yes to, and a pass lets the agent in unasked only beside that basis | the ruling | `PassesVetted`, `PassCarriedToAnotherBasis`, `PassOutlivedItsDelegation` |
| I6 | A seat is never given on a delegation whose revocation the host was told of while a seat named the person | review round 1 | `SeatedThoughToldSeated` |
| I6b | ...or told of at any earlier time | mine. **Does not hold**: #4458, closed in part since | `SeatedThoughToldAfterYes`, `SeatedThoughToldCold` |
| I7 | The host holds a person only once its policy has said yes to an agent of theirs | #4449's call | `PinOnlyAfterYes` |

I1, I5 and I7 survive a restart and every renewal, since the basis is in the pass. A seat that stays
connected is never asked again, whatever happens to its delegation: revoking evicts nobody.

## Running it

Nothing is installed. Download the pinned TLA+ tools into scratch and run the script:

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/delegated-seat/run-tlc.sh asBuilt SeatsVetted   # one check of one variant
docs/superpowers/formal/delegated-seat/run-tlc.sh --matrix              # every row of expected.txt
```

The matrix compares each verdict with `expected.txt`, and exits 1 if one differs. **A failure that
stops failing is a difference too**, so a change that makes the model blind to a known hole fails the
run. It is 102 checks and took about 6 minutes, two at a time, on a loaded 16-core laptop. `VARIANTS="asBuilt passNoBasis"` limits it to those variants. Each run has two workers and a
590-second limit, and its log, with any counterexample, is in `$OUT/<variant>-<check>/log`.

**A change to `settleSeat` or what it calls changes `DelegatedSeat.tla` in the same PR**, and
`expected.txt` with it. Say in the PR body which verdicts moved and why.

## What it models

One agent key, and the two peer ids it may claim. The host holds a seat under each id: none, connected
or partitioned, with its basis.

- **The agent** says Hello under either id, showing any delegation or none, with any pass it holds.
  It holds every delegation from the start and every pass the host signed that has not run out.
- **One settle pass is one step**, as the room's lock makes it: judge the delegation again, settle a
  window answer, give up seats, pin, then act on the seat decision (restore, take over, release, ask
  the policy, admit, or admit on the pass).
- **What the code does outside the lock falls between steps**: the policy (yes, no, too slow, a throw),
  the pin (done, or failed), the reconnect window (yes now, yes in a later step, or no).
- **The seat** drops, heals on a heartbeat, or goes. A connected seat is renewed its pass.
- **A person** revokes a delegation. The host is told at some later moment, and keeps the news only if
  it holds the person by then. A delegation or a pass may run out.
- **The host** restarts: seats and open exchanges go, passes stay. Its persona cache survives, or in
  one variant does not.

### Variants

Each is a `DelegatedSeat-<variant>.cfg`, with a line at the top saying what it is.

| Variants | What they are |
|---|---|
| `asBuilt` | #4449 at 69c17fd41a: two persons with one delegation each, one exchange at a time |
| `asBuiltScopes` | one person, two sets of scopes |
| `asBuiltForgetful` | a persona cache that a restart empties |
| `asBuiltExpiry` | one delegation, which may run out |
| `asBuiltTwoAtOnce` | one delegation, two exchanges open at once |
| `beforeRound2` | #4449 at 4fd57f063b: no seat under another id is given up |
| `noSkip`, `releaseAll` | two proposals, neither built: do not skip the release for a window answer; give up connected seats under another id too |
| the other eight | one fix taken out each: see the table below |

## Results (2026-12-24, TLC 2.19 from tla2tools v1.7.4)

Every counterexample is TLC's own; none was hand-built.

**As built.** The same at all five scopes, of 53,864 to 1,375,829 distinct states:

| Check | Verdict |
|---|---|
| `SeatsVetted`, `PassesVetted`, `PinOnlyAfterYes`, `SeatNotAsShown`, `SeatedOnDeadDelegation`, `PassCarriedToAnotherBasis`, `PassOutlivedItsDelegation`, `StaleNameOwnId`, `SeatedThoughToldSeated` | holds |
| `StaleNamePartitioned` | **violated**, in 16 steps: the window answer |
| `StaleNameLeftUnsettled` | **violated**, in 11 steps: the policy runs out after the seat drops |
| `StaleNameConnected` | **violated**, as designed |
| `SeatedThoughToldAfterYes`, `SeatedThoughToldCold` | **violated**: #4458 |

**Each fix taken out.** The first five are review round 1's holes, the next four round 2's, and the
last is one no review listed.

| Variant | The fix it removes | The hole | Check that turns red |
|---|---|---|---|
| `passNoBasis` | the pass says which delegation it was given on | a pass seats the agent as another person's, unasked | `PassCarriedToAnotherBasis`, `SeatsVetted` |
| `passNoBasis` | the same | a revoked agent comes back on its pass, and on each renewal of it | `PassOutlivedItsDelegation` |
| `holdSeatUntilPolicy` | the agent's own seat goes before the policy answers | a refused agent keeps the seat that names the person | `StaleNameOwnId` |
| `pinAfterSeat` | the person is pinned before the seat | a revocation heard between the seat and the pin is lost | `SeatedThoughToldSeated` |
| `restoreKeepsSeat` | a seat is restored only on its own basis | a plain seat never gains its person, and a revoked agent keeps theirs | `SeatNotAsShown`, `SeatedOnDeadDelegation` |
| `beforeRound2` | the release of partitioned seats under another id | a return under a new id leaves the old seat naming the person | `StaleNamePartitioned`, in 12 steps with no window |
| `noRecheckUnderLock` | the delegation is judged again in the step that seats | a revocation heard between the pass check and the seat is missed | `SeatedOnDeadDelegation` |
| `takeoverIgnoresBasis` | a takeover looks at the old seat's basis | a takeover under a new id inherits a person the agent does not show | `SeatNotAsShown` |
| `pinAtProof` | no pin before the policy says yes | a stranger fills the host's cache | `PinOnlyAfterYes` |
| `keepVetted` | a policy answer is dropped when the delegation it was about stops holding | the agent is seated as itself on a yes given to a person's agent | `SeatsVetted` |

The tenth hole, #4458, is the as-built `SeatedThoughToldCold` row.

**The proposals.** `noSkip` closes the window-answer order and leaves the other. `releaseAll` closes
both, by giving up connected seats, which Decided 12 rules out.

## Where the code decides it

Read after #4470, which gathered the comparisons into one pure function: `decideClaim`, in
`SeatDecision.kt`. **No decision moved**, so `DelegatedSeat.tla` and `expected.txt` stand as they were
checked at 69c17fd41a. The comments in the `.tla` file still use that commit's function names.
`DelegatedSeatTableTest` holds what the host decided before the change and after it.

| | Place | What it asks |
|---|---|---|
| 1 | `settlePersona` | does the delegation still stand, under the lock? |
| 2 | `decideClaim`, the policy's answer | was it about whom the agent shows now? |
| 3 | `decideClaim`, the pass | was it given for whom the agent shows now? |
| 4 | `SeatClaim.mayNotKeep` | was this seat given for anyone else? |
| 5 | `SeatClaim.namesAnother` | the same, for a seat that names a person |
| 6 | `returnPass` | which recorded pass is worth checking? |
| 7 | `presentedPass` | which presented passes are? |
| 8 | `GrantTrust.verify` (`:kuilt-identity`) | is a pass that names a person shown with that person's word? |
| 9 | `decideClaim`, `SeatRuling.pinFirst` | must the person be pinned before this step? |

`SeamRoom` calls 1 after `decideClaim` and before it acts, all under one lock. A ruling on a delegation
that has stopped holding is thrown away there, so that order matters.

`admitMember` takes a `SeatRight`, which `decideClaim` gives out and nothing outside its package can make.
A restore adds nobody and takes none: it is reached only from the `Restore` step.

A seat is given up in four places. `SeatStep.Release` is the one that knows about delegations: the claimed
id's seat, before or after the policy, or a partitioned one under another id, skipped for a spent window
answer. `settleSpentWindow`, `settleRestore` and `settleRestoreUnderNewId` act on a window's answer. The
two orders above are where the first kind meets the second.

| Invariant | Enforced by |
|---|---|
| I1 | 2, and `SeatStep.Admit` coming only from an `Admit` |
| I2 | 4, then `restoreSeat`, `supersedeSeat`, `admitNewMember` |
| I3 | 1 |
| I4 | 4 and 5, in `decideClaim`'s release of the claimed id's seat |
| I4b | 5, in `decideClaim`'s first rule |
| I5 | 3, 6, 7, 8, and `issueGrant` signing the seat's basis |
| I6 | 9, and `pinPerson` |
| I7 | 9, and `SeatStep.WrongPersona`, which pins nobody |

## What it does not cover

- **A list kept while the policy decides** (#4458, built after this model). `Hear` here drops any news of a
  person the host has not pinned. The code now keeps a list the person's own device shows the room while
  the host decides about their agent, and `pinPerson` replays it before the seat. It keeps the person's
  retirement and the revocation of their devices too (#4489), which the model never had: a delegation is
  revoked here only by the list. So the model loses more
  than the code does, and its `SeatedThoughToldAfterYes` and `SeatedThoughToldCold` rows overstate the
  hole. Both stay violated, and `expected.txt` stands: a list told before the agent knocks, or carried by
  someone else, is still lost. No seat decision moved. `RoomDelegationTest` and `EarlyRevocationsTest` hold
  the new rule.
- **Another key.** One key and one agent persona, so nothing here is about a stranger claiming the
  agent's id (`KeyConflict`, Decided 18) or a seat asked for as another persona (`SeatStep.WrongPersona`). So it
  could not see #4474: a key seated as its device, back as a persona, had its person pinned before it was
  refused, which breaks I7. `aKeyRefusedForItsPersonaPinsNobody` holds that. The fix moves no decision
  the model has, so the model and `expected.txt` stand.
- **The host revoking the agent's key or persona** (the cutoff, Decided 14). Only delegations change.
- **A person who delegates the same scopes again after revoking them.** A revocation is final here.
- **The pin running out.** The code drops it when the delegation ends; here it lasts until a restart.
- **A stale challenge.** A newer Hello or a Goodbye makes the exchange vanish, so a spent window answer
  is never left for a stale exchange to settle.
- **The wire.** Whoever rewrites the agent's frames can strip its delegation, which is the agent
  showing none. Forgery, replay and what the `Welcome` signs are the ProVerif models' subject.
- **Other members' view.** They show the `actingFor` the host signed in the roster entry, which
  [`host-statements.pv`](../README.md#the-hosts-statements-proverif-and-tla) checks (N5).
- **More than two ids, two persons, or one exchange beside another with two persons.** That last
  scope passed ten million states inside the time limit and was cut.
- **The code.** The model is a reading of `settleSeat`. Nothing checks that reading but review, and the
  counterexamples that became tests.
