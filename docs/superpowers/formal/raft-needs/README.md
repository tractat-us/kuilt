# A Raft leader that is too old for its own log

Some nodes of a Raft group may run an older build. An entry says in a number, `needs`, what a reader has to know. A node that knows less keeps
the entry and passes it on, and gives its app nothing from there on. This TLA+ model asks what such a node may do in an election: can an entry be lost, can an app be given what it reads
only by halves, and can the group be left with nobody who may lead (#4572)?

The design is [`session.md`](../../../architecture/session.md#raft-a-leader-that-is-too-old-for-its-own-log). The code follows it: `Office.Caretaker` and `SuccessorSearch` in `:kuilt-raft`, and `CaretakerTest`.

The model also has the gate by which a node refuses a leader that it does not know, and what a node does that was away while the voters changed (#4899). The code follows that part.

## The case that started it

`neverStands` is the design as it was first accepted: a node that is too old for its log never leads. TLC finds this in a group of three, N1 and N2 new and O old:

1. N1 leads and writes X, which O does not know. O stores it, so X is committed. N2 has not got it yet.
2. N1 goes for good.
3. O refuses N2 its vote, because its own log is longer. O may not stand. So nobody can lead, though a majority is up.

`neverOnceCommitted` lets O stand until it knows that X is committed. It ends the same way if O has heard that before N1 goes.

**So O stands, and leads as a *caretaker*.** It serves nobody and gives its app nothing new. It copies its log to the others. Then it hands over with `TimeoutNow` to a voter that has all of
that log and is not too old: to one at a time. A voter's first turn comes at once, and another one only after a wait. The model has no time, so here a caretaker tries each such voter once before it tries any again.

## What is modelled

- **Nodes of two or three builds.** Each knows entries up to its own number. An entry has what it says it needs, and what it does need.
- **Elections as in `RaftEngine`:** pre-vote, one vote for each term, the check of the log, `CheckQuorum`, and `TimeoutNow`, which skips the pre-vote.
- **Copying one entry or all of the log,** in any order among the followers, and a snapshot where the leader has thrown the entries away.
- **Commits by majority,** only through an entry of the leader's own term. An answer may be counted after its sender went down.
- **Crashes at any point,** the hand-over included. Term, vote, log and snapshot survive, the rest is lost. A node that is down may stay down for ever.
- **Elections that nobody needed,** begun by a slow network while there is a leader (*flaps*), and a `TimeoutNow` that is lost.
- **Uneven links:** two nodes that never hear each other, though others hear both. This is in one scope only.
- **Learners, and a change of voters** through a joint configuration, which takes effect once it is in the log.
- **Whom a node lets lead it,** in the scopes `addsNew` and `replaces`. It takes messages from a leader that its own configuration names, or that a voter named there is following in that term and has in its own configuration. The other scopes are older, and there a node takes them from anybody.

| Property | Says |
|---|---|
| `OneLeader` | no two leaders in one term |
| `Kept` | what is committed stays, and is the same on every node |
| `NothingHalfRead` | no app is given an entry, or a snapshot of one, that it cannot read |
| `Safe` | all three |
| `NoDeadEnd` | while the group is *able*, there is always a step that it takes by itself, until a leader that is not too old has committed |
| `Room` | no term reaches the highest one (9), so elections do not go round for ever |
| `Goes` | both |
| `NobodyLeftOut` | a leader at work reaches every node that is up and that it sends to |
| `All` | `Safe`, `Goes` and `NobodyLeftOut` |
| `NeverWaits` | `NoDeadEnd`, for every group with a majority up |
| `NoStrangers` | if anybody could be elected, then one of them would be followed by a majority |

*Able* means that somebody could be elected, and that whoever could be has a voter that it can reach, that a majority would elect and follow, and that knows every entry in the log of the one elected.

There is no temporal property. Each step that a group takes by itself moves something forward or starts an election, and that raises a term. So `NoDeadEnd` and
`Room` together say that the group gets there. If elections could go round between two caretakers, a term would reach 9.

`Room` says nothing in `addsNew` and `replaces`, where terms stop at 4. There a node can win whom too few would follow, and win again. Random timeouts end that when somebody else could win and be followed, and `NoStrangers` says that somebody could.

## Results (2026-12-29, TLC 2.19 from tla2tools v1.7.4)

The design holds `All` in every scope. `expected.txt` has every verdict.

| Scope | Nodes | Moves | Crashes | And | States |
|---|---|---|---|---|---|
| `moves` | 2 new, 1 old | 2 | 1 | | 73,870 |
| `crashes` | 2 new, 1 old | 1 | 2 | | 196,152 |
| `flaps` | 2 new, 1 old | 1 | 0 | 1 flap | 14,028 |
| `flapsCrash` | 2 new, 1 old | 1 | 1 | 1 flap | 382,030 |
| `loses` | 2 new, 1 old | 1 | 1 | 1 `TimeoutNow` lost | 12,393 |
| `oldTerms` | 2 new, 1 old | 0 | 3 | | 109,805 |
| `twoOld` | 1 new, 2 old | 1 | 1 | 1 `TimeoutNow` lost | 19,954 |
| `twoOldCrashes` | 1 new, 2 old | 1 | 2 | | 335,156 |
| `threeBuilds` | 1 of each of three builds | 2 | 1 | | 251,040 |
| `snapshots` | 2 new, 1 old | 1 | 1 | 1 snapshot | 50,277 |
| `fourVoters` | 2 new, 2 old | * | 1 | | 47,009 |
| `unevenLinks` | 2 new, 2 old | * | 0 | one new node hears only one old one | 9,864 |
| `learner` | voters: 1 new, 2 old; 1 new learner | 1 | 1 | | 171,916 |
| `promotesNew` | voters: 1 new, 2 old; 1 new learner | * | 1 | the learner takes the place of an old voter | 1,044,073 |
| `removesNew` | voters: 2 new, 1 old; 1 old learner | * | 1 | the learner takes the place of a new voter | 1,084,775 |
| `addsNew` | voters: 3; 1 learner; all of one build | * | 1 | the learner becomes the fourth voter | 217,438 |
| `replaces` | voters: 3; 1 learner; all of one build | * | 1 | the learner takes the place of a voter | 585,721 |

\* These six begin with a new leader that has already written an entry which only the new nodes know, and nobody has it yet. Nobody writes after that. From an empty log and with one move more, an earlier form of `promotesNew` and
`removesNew` passed 1.1 million states without an end, and that is no result.

**Random walks,** 4,000 in each scope, at most 600 steps long. They have up to 4 moves, 5 crashes, 3 flaps, 2 lost `TimeoutNow` and 2 snapshots, and terms up to 40. No walk broke `All`:

| Scope | Voters | States seen |
|---|---|---|
| `randomFive` | 3 new, 2 old | 292,644 |
| `randomFiveOld` | 2 new, 1 in between, 2 old | 287,995 |
| `randomChange` | 3 new, 2 old; an old learner takes the place of a new voter, and up to 2 changes | 512,585 |

**The limit: `NeverWaits` fails** (`twoOld`). One new node writes X and goes, and the two old ones have it. One of them is the caretaker until the new node comes back, or one is updated.
Nothing is lost.

**The vouching** holds `All` in both of its scopes, and `NoStrangers` in `addsNew`. Without it, a healthy leader leaves out for good a node that was away (`knowsOnlyItsOwn`).

**Its limit: `NoStrangers` fails** (`replaces`). A leader puts a new voter in the place of one of three, while another of the three is away. Then it goes. The new voter is elected, by the one that was away. That one knows
the leader that has gone, and the voter that was replaced, and neither can tell it who leads now. So the new leader has no majority until the old one comes back. Without the vouching it is the same.

**It took no crash.** With two changes of voters, which is one more than this model has, every node could be up. `a` was the only voter, and `c` was away and knew only `a`. Then `b` took `a`'s place, and made `c` a voter. `c` came back and refused `b`. `a` was up, and followed
nobody since it was removed. Today `b` refuses to make `c` a voter, because `c` has not caught up with it (#4906). What is left is a node that restarts, or meets a new term, half way through a leader's log, if the configuration in that half names only nodes that have left.

Each variant changes one rule:

| Variant | The rule it changes | Fails | What went wrong |
|---|---|---|---|
| `neverStands` | a node that is too old never stands | `Goes` | as above. `Safe` holds |
| `neverOnceCommitted` | it stands until it knows that such an entry is committed | `Goes` | the same |
| `leadsOn` | it leads like any other, as today, but for its app | `Goes` | it stays leader for good, and its app is given nothing. `Safe` holds |
| `stepsDown` | the caretaker steps down, and lets anybody stand | `Goes` | it is elected again, and again |
| `handsEarly` | it hands over to a node that lacks part of its log | `Goes` | that node cannot win, and the terms go round |
| `handsToAnyone` | it hands over to another old node too | `Goes` | two old nodes hand over to each other for ever |
| `handsToTwo` | it hands over to a second node without waiting for the first | `Goes` | with four voters, the two split the vote, the caretaker wins again, and the terms go round |
| `sameAgain` | it may hand over to the same node each time | `Goes` | one new node hears only the caretaker, stands, and cannot win. It is chosen again and again, though the other new node could win |
| `knowsOnlyItsOwn` | a node takes messages only from a leader that its own configuration names, as until #4899 | `NobodyLeftOut` in both scopes, `NoStrangers` in `addsNew` | the new voter leads with a majority behind it. A node that was away refuses it, and nobody tells that node better |
| `snapshotSilent` | a snapshot does not say what it needs | `Safe` | an old app is given a snapshot of what it cannot read |
| `forwardSilent` | a forwarded proposal does not say it either | `Safe` | an old leader writes it as an entry that anybody may read |
| `noLogCheck` | a voter does not compare logs | `Safe` | a committed entry is lost. This is Raft's own rule, and shows that the model can lose one |
| `countsOldTerms` | a leader commits an entry of an earlier term by counting its copies | `Safe` | the same |
| `votesTwice` | a voter does not remember its vote | `OneLeader` | two leaders in one term. Raft's own rule too |
| `writesNothing` | the caretaker writes no empty entry, commits nothing and finishes no change of voters | nothing in `twoOld`, `crashes` and `unevenLinks` | it is as safe, and the code would need a second kind of leader |
| `alwaysLate` | a node that is too old does not stand at all while one that is not could win | nothing in those three and `fourVoters` | so standing late cannot leave the group with nobody who stands |

`NoCaretaker`, `NeverHandedOver` and `NeverFinishes` must fail too. They show that the model reaches a caretaker, a hand-over that worked, and a caretaker that finishes a change of voters.

### What was asked of the model

- **A caretaker crashes in the middle of a hand-over.** What it copied stays in the logs, and an ordinary election follows.
- **It hands over to a node that is itself behind.** The rule does not allow that, and `handsEarly` shows why. The caretaker cannot be wrong about it: nobody else writes in its term, and
  what it writes itself says 0.
- **Two caretakers in turn.** That happens: the first crashes, and the other old node wins. The terms stay bounded, because each hands over as soon as a new node has the log.
- **An entry of the caretaker's own term.** It is the empty entry of any new leader. With it the caretaker commits what older leaders left, and finishes a change of voters whose first half is committed. `All` holds in every scope, so also while voters change.
- **Several new nodes to choose from.** The first model let the caretaker hand over to two of them at once. Every scope with three voters held, and so did the random walks. `promotesNew`
  failed after 1.3 million states: the two split the vote, over and over. `fourVoters` now shows the same in a small scope.
- **A new node that others do not hear.** `unevenLinks` has one. The caretaker is deposed by it, wins again, and then takes the other new node.
- **A change of voters that becomes committed during a hand-over.** The caretaker finished it at once in an earlier form. The voter that it had chosen then lacked an entry and lost. It cost one election, and broke nothing. Now the caretaker writes nothing until
  the hand-over is over.
- **A learner or a change of voters.** A caretaker begins no change of voters. A learner cannot take over from it. A node that a change makes a voter can, once the caretaker has that change in its log. If it has not, the
  group may wait, and *able* leaves that case out.

`holds` means none within the scope, not a proof.

## Running it

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/raft-needs/run-tlc.sh neverStands crashes Goes
docs/superpowers/formal/raft-needs/run-tlc.sh --matrix
```

The matrix takes about 45 minutes with four runs at once (`JOBS=4`) on a busy laptop. `promotesNew` and `removesNew` take most of it, about a quarter of an hour each with `WORKERS=4`. Neither Gradle nor CI runs it. A `VIOLATED` run leaves its trace in the log under `OUT`.

## What it leaves out

- **Anything past the bounds in the tables.** In a full search nobody writes more than twice, there are at most three crashes, and a change of voters meets one crash and no other write.
- **Five voters in a full search.** They are only walked at random.
- **Messages on their way.** Copying, voting and answering are one step each. Only a `TimeoutNow` travels. That late and repeated messages do no harm is Raft's own rule, and is not checked here.
- **A node that is updated,** or goes back to an older build. An update only makes it know more. Going back means that it wipes its log and joins again.
- **Links that come and go,** and a link that works one way only.
- **Time.** "One at a time" is a timer in the code. The model takes it that the caretaker has heard from the first voter by then, if that voter stood. If the request comes later than that, two can stand at once and split the vote. Random timeouts make that
  unlikely to go on, and not impossible. In the same way it does not say how late a too-old node stands.
- **A second turn while another voter still catches up.** The code gives it after a wait. Without a wait it is `sameAgain`, which goes round for ever, so the model cannot have it. In the model every voter that is up gets the log in the end. In a network one may not, and
  the wait is there for that. The model does not show that it is long enough, nor when the group says that it waits. That rests on `CaretakerTest`.
- **A voter that can read the log, but that the caretaker alone cannot reach** (#4943). The others hear the caretaker and refuse that voter, so the group waits. *Able* leaves it out, since it asks for a voter that the one elected can reach.
- **Reads, proposals that wait, and what the app is told.** `session.md` says what they do.
- **The fields that say who is too old, and who is a caretaker.** The model looks at the other node itself. In the code the answer to a copy says it, and nobody but the caretaker writes to that log in its term. So the answer stays true.
- **A group that today's Raft leaves stuck as well.** `randomChange` found one, with no entry in it that is too new for anybody. A leader wrote a change that makes a learner a voter, and only it has that change. Another leader's
  entry reached only the learner. Then two of the five voters are down, that other leader among them. The first leader now needs the learner's vote, and the learner refuses, since its own log is newer. The other two that are
  up have no majority without the first leader. It ends when either of the two comes back. *Able* leaves this out, and the caretaker does not change it.
- **The question itself.** A node that was away sees at once whom its voters follow, and looks again each time. In the code it asks them, once in an election timeout, and an answer holds for the rest of that term.
- **What each condition of the vouching is for.** The only variant here is no vouching at all. That the word is for one term, one leader and one voter of the node's own configuration, and that two names are an alarm, rests on the tests `VouchedLeaderTest` and
  `VouchedLeaderInAGroupTest`.
- **That a leader makes no voter of a node that has not caught up, and wants a majority of the new voters that has** (#4906). The leader in the model may make any learner a voter, so the model has more runs than the code. The case behind this rule needs two changes of voters, and a run here has one. A second one would
  multiply the states of the largest scopes. So the rule rests on the tests in `VoterCatchesUpFirstTest`.
- **Damaged storage and hostile nodes.** So it says nothing about a voter that lies about whom it follows.
