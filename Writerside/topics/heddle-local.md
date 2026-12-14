# Fair share in one program

A build farm has four agents and two teams. Web pays for three parts and
mobile for one. Each time an agent frees up, someone must say whose build
runs next. Heddle can make that call inside your own program, with no
network and no extra servers.

It keeps the promise over time, not build by build. A team that sat idle
does not come back owed a pile of turns. A build that ran long pays for
every minute.

> **Beta.** This engine is built and heavily tested, and its API can still change.

This page follows one farm from its first build, through a change to its tree,
to a crash and a restart. Every example is one compiled sample,
`sampleBuildFarm`, quoted in order. Every result a code block shows is a check
in that sample, so the examples cannot drift from what the engine does.

## Draw the tree

Write down who shares the farm and in what proportions:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// Two teams share the farm's build agents. Web gets three parts to mobile's one.
val farm = draft("farm") {
    group("web", Weight.of(3)) { lane("builds") }
    group("mobile") { lane("builds") }
}
val web = farm.groupId("web", "builds")
val mobile = farm.groupId("mobile", "builds")
```

![The farm splits into web, at weight 3, and mobile, at weight 1. Each team has one lane called builds.](heddle-local-farm.svg)

A **group** divides its share among its children. A **lane** is where work is
charged, so it is what a build belongs to. Each weight is relative to its
siblings: web's 3 against mobile's 1 means three quarters of the agents' time
goes to web while both teams have work queued. Groups nest, so web could split its share between a
`pull-requests` lane and a `nightly` lane, at weights of its own.

`groupId` turns a path of names into the id the engine uses. The two lanes are
both called `builds`, and they are still different lanes, because an id is the
whole path.

A group with a `template()` takes children your program attaches while it
runs: one per customer, say, all at the same weight. When the tree comes from
an admin's file rather than code, decode a `TopologyDocument` and call
`Topology.from`, which lists every problem with an address instead of throwing.
For the person writing that file, `TopologyDocument.JSON_SCHEMA` is a JSON Schema
of the document that an editor uses to complete and check it, in JSON or YAML. Each
release's copy is `kuilt-heddle-core/schema/topology-document.schema.json` at
that release's tag, for your own schema to reference with `$ref`.
[Letting an admin reshape the tree](heddle-local-editor.md) builds a settings
page on that document, with the app's own settings carried on each node.

**A rename or a move is a delete plus an add.** A child is known by its name and
its place in the tree. Rename it, or move it under another group, and the engine
retires the old child and starts a new one with no fairness history.

The tree is not fixed. You can change it while builds run, and
[Change the tree while builds run](#change-the-tree-while-builds-run) shows how.

## Start the engine

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// A build takes about 3 minutes, so a lease reserves 3 when the caller knows no better.
val policy = LocalPolicy(defaultReservation = 3L)
// Load the tree into an engine. Lease ids it hands out carry the epoch, 0 here.
val (heddle, booted) = LocalHeddle.fromTopology(farm, policy, epoch = 0L)
check(booted.refusals.isEmpty())

// Nothing to hand out until the engine knows how many agents there are.
val both = setOf(web, mobile)
check(heddle.acquire(waiting = both, eligible = both, startedAt = 0L) == AcquireOutcome.SupplyExhausted)
heddle.reconcileCapacity(totalSlots = 4L)
```

`LocalHeddle.fromTopology` loads the tree into an engine called `heddle`, which
the rest of this page uses. Every lease id it hands out is stamped with `epoch`,
which [a restart](#when-the-engine-restarts-too) raises. It also says what the
start did. `booted.refusals` names each group it left out because its children's
weights do not fit together. Here that list is empty, and the check says so.

Heddle counts in whatever unit your program counts time in. Here it is minutes.
It never reads a clock: every time is a number you pass in, so a replay of the
same calls makes the same choices.

Before it can hand out time, the engine needs a supply of it. `reconcileCapacity`
tells it how many agents run at once, and from then on it keeps its own supply
topped up. When its supply would drop below one round of builds (every agent once,
at the default estimate), it refills to two rounds. Until you call it, an
`acquire` the engine cannot fund answers `SupplyExhausted` and changes nothing.
Call it again whenever the farm grows or shrinks.

## Lease one agent at a time

When an agent frees up, ask who goes next, run that build, and report how long
it took:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// One build: lease a slot, run it, and charge the minutes it took.
fun build(waiting: Set<GroupId>, startedAt: Long, minutes: Long = 3L): GroupId {
    val out = heddle.acquire(waiting, eligible = waiting, startedAt = startedAt)
    check(out is AcquireOutcome.Acquired)
    check(heddle.complete(out.lease.id, actualCost = minutes, waiting = waiting) is LeaseOutcome.Done)
    return out.lease.leaf
}
```

`acquire` opens a **lease**: one agent, given to one lane, with an estimate of
the time it will take set aside. `complete` closes it and charges the real time.
`startedAt` is stored on the lease for your own bookkeeping. No pick ever reads it.

Two sets steer each pick. `waiting` is every lane with work queued. `eligible`
is the lanes this particular agent can run, which is usually all of them. The
difference matters, and the Mac agent further down shows why.

The first eight builds, with every build finishing on its estimate:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// Ask who goes next without changing anything, then run the first eight builds.
val firstEight = listOf(web, mobile, web, web, web, mobile, web, web)
check(heddle.previewPicks(mapOf(web to 8, mobile to 8), both, List(8) { 3L }) == firstEight)
check((0 until 8).map { build(both, startedAt = it * 3L) } == firstEight)
```

Six to two: three to one. `previewPicks` answers "who goes next?" for several
builds ahead without moving anything, and the real builds then match it.
[Showing who goes next](heddle-local-preview.md) turns it into a status line a
person can read.

![The first eight builds go web, mobile, web, web, web, mobile, web, web. After mobile's quiet spell, the next eight follow the same pattern.](heddle-local-turns.svg)

## Ask why a team is waiting

Mobile has a build queued and web got the agent. `explain` says why:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// Mobile is waiting and level with web, so it loses the ninth pick on its deadline.
check(
    heddle.explain(mobile, waiting = both, eligible = both) ==
        WaitExplanation.BehindAtLevel(
            parent = farm.groupId(),
            nextChild = farm.groupId("web"),
            leafSideVirtualService = Rational.of(6L),
            front = Rational.of(6L),
            eligibleFront = Rational.of(6L),
        ),
)
check(heddle.explain(web, waiting = both, eligible = both) == WaitExplanation.WouldBePickedNext)
// Of four agents, web is owed three and mobile one.
check(heddle.entitlement(web, waiting = both, totalSlots = 4L) == Rational.of(3L))
check(heddle.entitlement(mobile, waiting = both, totalSlots = 4L) == Rational.ONE)
```

`explain` runs the very pick the next `acquire` would make, on a throwaway copy,
so its answer always agrees with what happens next. Here it says that at the top
of the tree, the farm picks web. The first number is mobile's progress: the time
it has been given, divided by its weight. The other two are lines it is judged
against, an average over everyone waiting and over everyone this agent can run.
Mobile sits at 6, level with both, so it was in the running. It lost because
web's next build ends sooner by that same measure.
[How the next turn is chosen](heddle-local-turns.md) explains those numbers and
works this exact moment out by hand.

The other answers are plainer: `NotWaiting` (nothing queued), `NotEligible`
(this agent cannot run it), `NoLiveLineage` (the tree is being reshaped around
it) and `SupplyExhausted`. A log line or a metric should use the answer's `kind`
and its group ids. The numbers move on every pick.

`entitlement` is the fair share as a number of agents: of four, web is owed
three while both teams keep work queued. To turn every answer `explain` can give
into words a person can act on, from a running engine or a saved one, see
[Explaining a wait](heddle-local-explain.md). For a table with a share, a
distance from it and a reason on every row, see
[Is it fair right now?](heddle-local-shares.md)

## A build that runs long

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// The ninth build is web's, and it runs 9 minutes against its 3-minute estimate.
val ninth = heddle.acquire(both, both, startedAt = 24L)
check(ninth is AcquireOutcome.Acquired && ninth.lease.leaf == web)
check(heddle.complete(ninth.lease.id, actualCost = 9L, waiting = both) == LeaseOutcome.Done(charged = 9L, overrun = 6L, unrecorded = 0L))
// All nine minutes count: web is now past the line, so mobile goes next.
check(
    heddle.explain(web, waiting = both, eligible = both) ==
        WaitExplanation.BehindAtLevel(
            parent = farm.groupId(),
            nextChild = farm.groupId("mobile"),
            leafSideVirtualService = Rational.of(9L),
            front = Rational.of(33L, 4L),
            eligibleFront = Rational.of(33L, 4L),
        ),
)
```

The estimate only decides how much time to set aside. `complete` charges what
the build really took, and the six extra minutes are reported as the overrun. A
charge is never refused, even when it is bigger than the estimate. Web paid for
its long build by moving ahead of the line, so mobile gets the next agent. A
build that finishes early hands the unused minutes back the same way.

## A team that goes quiet

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// Mobile's queue empties, and web runs twelve builds alone.
check((0 until 12).map { build(setOf(web), startedAt = 30L + it * 3L) }.all { it == web })
// Mobile comes back 3 behind web, as it left: still owed web's long build, not the twelve it sat out.
check(heddle.explain(mobile, waiting = both, eligible = both) == WaitExplanation.WouldBePickedNext)
val webAhead = heddle.explain(web, waiting = both, eligible = both)
check(webAhead is WaitExplanation.BehindAtLevel && webAhead.leafSideVirtualService == Rational.of(21L))
// The line is (3 · 21 + 18) / 4: mobile sits at 18.
check(webAhead.front == Rational.of(81L, 4L))
check((0 until 8).map { build(both, startedAt = 66L + it * 3L) } == listOf(mobile, web, mobile, web, web, web, mobile, web))
```

While mobile had nothing queued, web used every agent, which is the point of
sharing. When mobile's work returns, it is not twelve builds behind web, or
mobile would take agent after agent until it caught up. It comes back exactly
as far behind as it was when it went quiet: web's long build still counts, so
mobile is owed one more build than the three-to-one pattern gives it. It takes
that build first, and then the pattern resumes. Pausing neither costs a team its
place nor buys it a better one.

A team counts as quiet only when it is missing from `waiting`. A team that is
waiting but cannot run on this agent is not quiet, and keeps its place. A team
with a build still running but nothing queued is quiet, and that case has
[one known gap](#how-fair-is-it).

## No more than one at once

Some work should never run twice at the same time, however many agents are
free. Deploys are a good example. Give that lane a ceiling with `maxConcurrent`:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleConcurrencyCeiling -->

```kotlin
val tree = draft("pool") {
    lane("deploys", Weight.of(3), maxConcurrent = 1)
    lane("builds")
}
// …
val deploy = (heddle.acquire(queued, queued, startedAt = 0L) as AcquireOutcome.Acquired).lease
check(deploy.leaf == deploys)
// Deploys weigh three times as much, but one is already running, its ceiling.
check(heddle.explain(deploys, waiting = queued, eligible = queued) == WaitExplanation.AtCeiling(deploys, limit = 1L))
check(heddle.entitlement(builds, waiting = queued, totalSlots = 4L) == Rational.of(4L))
check((heddle.acquire(queued, queued, startedAt = 1L) as AcquireOutcome.Acquired).lease.leaf == builds)

heddle.complete(deploy.id, actualCost = 1L, waiting = queued)
// Deploys kept their place while they waited at the ceiling, so the agent the deploy freed is theirs.
check(heddle.explain(deploys, waiting = queued, eligible = queued) == WaitExplanation.WouldBePickedNext)
check(heddle.explain(builds, waiting = queued, eligible = queued) is WaitExplanation.BehindAtLevel)
```

While one deploy runs, the next agent goes to builds, though deploys weigh three
times as much. `explain` answers `AtCeiling` and names the lane and its limit.
`entitlement` counts a capped lane out, so builds are owed all four agents.
But deploys are not quiet: they still have work waiting, so they keep their
place in line. When the deploy finishes, the agent it freed goes to the next
deploy, and deploys run one at a time for as long as they have work. If the
ceiling stops holding them back, because it is raised or the pool shrinks,
deploys come back close to level with builds, with no backlog of turns to catch
up on.

A ceiling of `0` pauses a lane. On a group it counts every build beneath it, and
in a group's template it caps each attached child on its own. When several are full on the
way down, `explain` names the one nearest the top. A ceiling never stops or
refuses a build that is already running.

## Better estimates, and other endings

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// The next free agent is a Mac, which only mobile builds use. Mobile's last build took
// 7 minutes, a better estimate than the default.
val estimated = heddle.acquire(waiting = both, eligible = setOf(mobile), startedAt = 90L, reservation = 7L)
check(estimated is AcquireOutcome.Acquired && estimated.lease.reserved == 7L)
// Still running at 7 minutes, it asks for 3 more, then finishes at 8.
check(heddle.extend(estimated.lease.id, amount = 3L, waiting = both) == LeaseOutcome.Done(charged = 0L, overrun = 0L, unrecorded = 0L))
check(heddle.complete(estimated.lease.id, actualCost = 8L, waiting = both) == LeaseOutcome.Done(charged = 8L, overrun = 0L, unrecorded = 0L))
// A build cancelled before it ran is charged nothing.
val cancelled = heddle.acquire(both, both, startedAt = 98L)
check(cancelled is AcquireOutcome.Acquired)
check(heddle.cancel(cancelled.lease.id) == LeaseOutcome.Done(charged = 0L, overrun = 0L, unrecorded = 0L))
// Someone started a mobile build by hand. Admit it: no pick, but it is charged like any other.
// Naming who else is waiting keeps the scheduler's view of the queue as a pick would leave it.
val byHand = heddle.admit(mobile, waiting = both, startedAt = 99L)
check(byHand is AcquireOutcome.Acquired)
check(heddle.complete(byHand.lease.id, actualCost = 4L, waiting = both) == LeaseOutcome.Done(charged = 4L, overrun = 1L, unrecorded = 0L))
```

- **A Mac agent.** Web is still waiting, but this agent cannot run its builds,
  so only mobile is eligible. Web keeps its place for the next agent it can use.
- **An estimate.** How long the lane's last build took is a good guess for the
  next. A closer estimate makes the order fairer while builds are running. The
  charge is corrected at `complete` either way.
- **`extend`** sets aside more time for a build still running. It is optional:
  `complete` charges an overrun anyway.
- **`cancel`** closes a lease for a build that never ran, and charges nothing.
  A build that ran settles with `complete` at the time it took, even one that
  failed or was stopped halfway.
- **`admit`** charges work that started without a pick, such as a build someone
  ran by hand. It is never refused for lack of supply, because the work is already
  running. Pass `waiting` too, and the scheduler sees the queue as a pick would
  have, so a lane that sat idle and comes back is placed as a pick would place it.

### Handing back part of an estimate

Sometimes a slot is leased before anyone knows which build it will run, so it
is leased at the longest build any team might send. Once the pick names the
lane, its next build may be much shorter. `shrink` hands back the difference:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleShrinkAfterPick -->

```kotlin
val queued = setOf(heavy, light)
val picked = heddle.acquire(waiting = queued, eligible = queued, startedAt = 0L)
check(picked is AcquireOutcome.Acquired && picked.lease.reserved == 8L)

// The winner's next job takes 2 units: hand back the other 6 before anything else happens.
check(heddle.shrink(picked.lease.id, amount = 6L) == LeaseOutcome.Done(charged = 0L, overrun = 0L, unrecorded = 0L))
check(heddle.snapshot().leases.single().reserved == 2L)
```

Straight after the pick, before any other call, a shrink leaves the books
exactly as if the lease had been opened at the smaller size. Later it is a
refund like any other. It charges nothing and the lease stays open, so the
build still settles with `complete`. It throws `IllegalArgumentException` for
an amount below 1 or above what the lease reserves. `extend` is its opposite,
for a build that turns out longer. A queue that knows each build's estimate
needs neither by hand: `previewPicks` over queues, and the coroutine pool in
[Waiting your turn](heddle-local-pool.md), shrink or extend each lease to the
winner's next build at the grant.

The three ways to close or trim a lease, side by side:

| Call | For | Charges | Lease afterwards |
|---|---|---|---|
| `complete(lease, actualCost, waiting)` | Work that ran, however it ended | What it cost | Closed |
| `cancel(lease)` | Work that never ran | Nothing | Closed |
| `shrink(lease, amount)` | An estimate that was too big | Nothing | Open, reserving less |

## Change the tree while builds run

Shares get renegotiated, and teams come and go. A web build is running when the
farm's admin saves a new tree: web drops from three parts to two, and a new
`forks` group takes one part, shared by the contributors' forks:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// A web build is running when the admin saves a new tree: web drops to two parts, and a new
// group shares one part among contributors' forks, which the program names as they open.
val running = heddle.acquire(setOf(web), setOf(web), startedAt = 100L)
check(running is AcquireOutcome.Acquired)
val grown = draft("farm") {
    group("web", Weight.of(2)) { lane("builds") }
    group("mobile") { lane("builds") }
    group("forks") { template() }
}
check(heddle.apply(grown, generation = 1L).refusals.isEmpty())
// The running build moved onto web's new weight, and finishes as if nothing happened.
check(heddle.complete(running.lease.id, actualCost = 3L, waiting = setOf(web)) == LeaseOutcome.Done(charged = 3L, overrun = 0L, unrecorded = 0L))
```

`apply` takes the whole new tree, works out what changed, and makes every change
in one step, so no pick ever sees a tree halfway through. `generation` counts
your reloads, and the engine uses it to name the parts a reload adds. Reusing a
number is safe, because the engine moves it past any it already holds. When a
person makes the edit from a settings page, the checked form
`apply(new, generation, startedFrom)` saves only if nobody else saved first;
[Letting an admin reshape the tree](heddle-local-editor.md) walks that loop.

A build that was running when its team's weight changed carries on. It keeps
its lease, and `complete` charges it once, as usual. From your side, nothing
changed. The team itself starts again at its new weight, level with the line.
It is neither owed for its past nor charged for it.

Forks open and close while the farm runs, so the tree cannot list them. A group
with a `template()` takes children your program attaches as it goes:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// A contributor opens a fork. Attach it, and it can be leased like any lane.
check(heddle.attach(listOf("forks"), "ana", generation = 2L).refusals.isEmpty())
val ana = grown.attachedChildId(listOf("forks"), "ana")
val forkBuild = heddle.acquire(setOf(ana), setOf(ana), startedAt = 103L)
check(forkBuild is AcquireOutcome.Acquired && forkBuild.lease.leaf == ana)
// The fork closes while its build runs. It takes no new builds, and waits for this one.
val closing = heddle.detach(listOf("forks"), "ana").refusals.single()
check(closing is StepRefusal.Draining && closing.child == ana && closing.blockingLeases == listOf(forkBuild.lease))
check(heddle.acquire(setOf(ana), setOf(ana), startedAt = 104L) is AcquireOutcome.NoLiveLineage)
check(heddle.complete(forkBuild.lease.id, actualCost = 3L, waiting = setOf(ana)) == LeaseOutcome.Done(charged = 3L, overrun = 0L, unrecorded = 0L))
// Its last build is done, so the same detach now finishes.
check(heddle.detach(listOf("forks"), "ana").refusals.isEmpty())
```

A group is named by its path from the top, here `listOf("forks")`, and the
child by its own name. `attachedChildId` turns the pair into the id you lease
with. Every child of `forks` gets the weight its template gives, 1 by default.

**Templates nest.** A template can carry a template of its own, so a CI queue
can attach a repository and, beneath it, each of its authors:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleNestedAttach -->

```kotlin
// Attaching an author attaches its repository too, in the same unit.
val kuilt = GroupPath.Attached(listOf("repos"), "kuilt")
val alice = GroupPath.Nested(kuilt, "alice")
check(heddle.attach(alice, generation = 1L).refusals.isEmpty())
val aliceId = checkNotNull(ci.findGroupId(alice))
check(aliceId == GroupId("ci/repos/!kuilt/!alice") && ci.findPath(aliceId) == alice)
```

A `GroupPath` names an attached child at any depth, and attaching the author
attaches its repository too. `findGroupId` and `findPath` turn a path into an
id and back. The id is only a name: read the path back with `findPath` rather
than parsing it. Work is charged to the deepest level, the author, and
detaching the repository closes every author beneath it, waiting for their
running builds like any removal.

**Taking something out waits for its builds.** A fork you detach, or a lane a
reload leaves out, closes at once: nothing new is leased there, and `acquire`
answers `NoLiveLineage`. Builds already running on it finish normally. Until
they do, the change comes back in `refusals` as `Draining`, naming the leases it
waits for. Once they finish, make the same call again and the removal completes.
If a build's work is gone, [`reconcileLeases`](#after-a-crash) finds it, so a
lost build holds a removal up only until you settle it.

Each child's change lands on its own. When one child's change cannot land yet,
because it is draining or was refused, that child is held back. So is any group
above it whose change must retire an old part, such as a reweight or a removal,
and that group is listed in `refusals` too. A new group held back takes the
groups beneath it along, and each is listed. If that group is waiting for builds,
they wait as `Draining` too. No lane runs under a group the engine never added,
and an `attach` there is refused the same way. A group that was already running keeps its old part, so a new
lane under it still lands. Every other change in the same
reload still lands. Call `apply` with the same tree later, and only
what is left is done.

Two finer points:

- **`Refused` is the other answer.** It means the engine could not make a
  change for a reason that waiting on its own leases will not cure, and its
  `reason` says why. That child is left as it was.
- **An overrun nobody pays for.** While a team at the top of the tree drains
  away, one of its last builds may run long. `complete` reports the overrun in
  `Done`, but it is counted against no one.

## After a crash

The agent host restarts. Some builds the engine still holds leases for are gone,
and the host may be running one the engine never heard of:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// Two builds are running when the agent host restarts. It comes back running only one of
// them, and one build the engine never leased.
val kept = (heddle.acquire(both, both, startedAt = 110L) as AcquireOutcome.Acquired).lease
val lost = (heddle.acquire(both, both, startedAt = 111L) as AcquireOutcome.Acquired).lease
val stranger = LeaseId(epoch = 0L, seq = 999L)
val found = heddle.reconcileLeases(live = setOf(kept.id, stranger), now = 125L)
check(found.unknown == listOf(stranger))
val orphan = found.orphaned.single()
check(orphan.lease == lost && orphan.elapsed == 14L && orphan.granted == 3L)
// It ran 14 minutes on a 3-minute lease, which a lost build cannot prove: charge the 3.
check(heddle.complete(orphan.lease.id, orphan.defaultSettlement, waiting = both) == LeaseOutcome.Done(charged = 3L, overrun = 0L, unrecorded = 0L))
// Settled once, it is gone: a second settlement changes nothing.
check(heddle.complete(orphan.lease.id, actualCost = 14L, waiting = both) == LeaseOutcome.Unknown)
```

`reconcileLeases` compares the leases the engine holds with the work you say is
still running, and reports both kinds of mismatch. It changes nothing; settling
is your call. An **orphan** is a lease whose work is gone, with how long it has
been since it started. The default settlement, `defaultSettlement`, charges that
time but no more than the lease was given, since a lost build cannot show that
it really ran long. If you have evidence that it did, pass more. Work that will
resume belongs in `live`, so it never becomes an orphan.

## When the engine restarts too

So far only the agent host went down. If the program that runs the engine
restarts as well, save the engine first and load it back after. Three rules
keep that safe:

- **Store the saved form exactly as it comes.** Do not edit it, or rebuild it
  from parts. The engine reads it back whole, and checks it on the way in.
- **Restore under a higher epoch.** Keep a boot counter on disk and raise it on
  every start. Lease ids are numbered afresh in each epoch, so a reused epoch
  could hand out an id that an earlier run already used.
- **Upgrade one release at a time.** Each release reads the format the release
  before it wrote, as well as its own. A snapshot from 0.7.5 still loads in
  0.7.6. 0.7.6 no longer keeps the origin 0.7.5 stored, so it folds that number
  into the positions as it reads them, rounding up, so that no lane gains a turn.

The farm's engine restarts while `kept` is still running:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleBuildFarm -->

```kotlin
// Now the engine's own program restarts, with `kept` still running. Under your scheduling
// lock, take a snapshot, then encode it and store the text exactly as it comes.
val stored = Json.encodeToString(LocalHeddleSnapshot.serializer(), heddle.persist())

// After the restart, decode it and restore under a higher epoch: keep a boot counter, raise it.
val decoded = LocalHeddle.decode(stored, Json)
check(decoded is RestoreResult.Restored && decoded.snapshot.epoch == 0L)
val restored = LocalHeddle.restore(decoded.snapshot, policy, epoch = 1L)
// It would pick exactly as the old engine would have.
val ahead = mapOf(web to 8, mobile to 8)
check(restored.previewPicks(ahead, both, List(8) { 3L }) == heddle.previewPicks(ahead, both, List(8) { 3L }))
// The build that was running finishes on the new engine, charged as it would have been.
check(restored.complete(kept.id, actualCost = 3L, waiting = both) == LeaseOutcome.Done(charged = 3L, overrun = 0L, unrecorded = 0L))
// A lease settled before the restart is named as one from an older epoch.
check(restored.complete(lost.id, actualCost = 3L, waiting = both) == LeaseOutcome.Stale(currentEpoch = 1L))
// The agent count came back too, so it leases at once, and new ids carry the new epoch.
val next = restored.acquire(both, both, startedAt = 130L)
check(next is AcquireOutcome.Acquired && next.lease.id.epoch == 1L)
```

`persist` takes a **snapshot**: one value holding everything the engine needs
to carry on. Take it from the same place you call the engine from, since the
engine is not thread-safe. The value itself never changes, so encoding and
writing it can happen anywhere.

`restore` starts an engine from it. Every lease that was open is open again
under its old id, so `complete` works on it as before. The agent count comes
back, so there is no need to call `reconcileCapacity` again, though doing so is
harmless. The engine also keeps what it needs to pick in the same order, and
the tree it last loaded. The one thing not saved is the policy, so pass the same
`LocalPolicy` the old engine ran with.

An old lease id that is no longer open now answers `Stale`, not `Unknown`, so
you can tell "from before the restart" apart from "never heard of it". Builds
that died with the old program are still leases on the new one. Find and settle
them with [`reconcileLeases`](#after-a-crash), as above.

`restore` throws `IllegalArgumentException` if the epoch is not above the
snapshot's. Raise your boot counter even when you restore the same snapshot a
second time, say after a crash straight after the first restore. Two engines
under one epoch can hand out the same lease id.

A removal that was still waiting for its builds when the engine stopped is still
waiting after the restore. Call `apply` with the same tree once those builds
finish, and the removal completes, exactly as it would have before.

### What a snapshot holds

- **The books**: every part of the tree, and everything handed down and charged.
- **Every open lease**, with its id, the path it was charged down, and its
  `startedAt`.
- **The engine's memory of who was quiet**, so a team waking up is held level
  just as the old engine would have held it.
- **The agent count** last given to `reconcileCapacity`.
- **The tree last passed to `apply`**, or the one the engine started from.
  Attached children are in the books, so they come back too.
- **The epoch** of the engine that took it.

Not kept: the `LocalPolicy`, which `restore` takes afresh, and the counter that
numbers lease ids, which starts again at zero under the new epoch.

### What the saved form looks like

Encoded, a snapshot is a two-item list, `[formatVersion, state]`, as a JSON
array or a CBOR array. Both formats are tested. The module brings no format of
its own, so add `kotlinx-serialization-json` or `kotlinx-serialization-cbor` to
your build. Do not use ProtoBuf: it writes a snapshot but cannot read the books
back, because their maps hold other maps. The list is a list rather than an
object so that a store that reorders an object's keys, as Postgres `jsonb` does,
cannot move `state` ahead of the version. Equal snapshots encode to equal bytes.

`LocalHeddleSnapshot.FORMAT_VERSION` is the format this release writes, and
`SUPPORTED_FORMAT_VERSIONS` lists the formats it reads. 0.7.5 writes and reads
format 1 alone. It is the first frozen format: a later release that changes what
it means ships a reader for it. A consumer coming from 0.7.4 starts from its
topology again. 0.7.4's snapshots also say format 1, in an older layout, and
are not read: they fail to decode, so do not keep them across the upgrade.

`decode` reads the version first and never throws for what the bytes hold.
It gives one of three answers:

- **`Restored`** holds the snapshot, ready for `restore`.
- **`UnsupportedVersion`** means this release does not read the format the
  bytes were written in. It names the format it found and the formats it reads.
  Either a newer release wrote them, or a development build of 0.7.5 did, in
  format 2.
  The engine reads nothing past the version, so nothing is half-loaded.
- **`Corrupt`** means the bytes are not a snapshot, or hold one that does not add
  up, such as a lease on a part of the tree the books do not hold. Its `reason`
  says which. A snapshot the engine built always adds up, so one that does not
  was damaged or changed after it was written.

The check on the way in is about shape and consistency. Every open lease must
reserve a positive amount and come from an epoch no later than the snapshot's.
Its path must lead from the top of the tree to its lane, over parts the books
hold and none that has retired. The leases must be in id order, and the tree
must be valid. The check does not ask whether every number is one an engine could
have reached. A huge but well-formed reservation still decodes. So read
snapshots only from storage your own program writes.

### Keeping a log of what changed

Some programs keep a log: each decision the engine made, with the state it made
it on, so the decision can be checked again later from the file alone. Saving
the whole engine on every line repeats almost everything. With 48 lanes in the
tree, one snapshot is about 24 KB as JSON, and the change one pick makes is
about 1 KB.

So save a full snapshot now and then, and between them only what changed since
that snapshot. `persistSince(full)` returns that change as a `LocalHeddleDelta`.
To read a line back, decode its full snapshot, then hand both to
`decodeDelta`:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleLocalDeltas -->

```kotlin
// Under your scheduling lock: a full copy, kept in memory and stored.
val full = heddle.persist()
val storedFull = Json.encodeToString(LocalHeddleSnapshot.serializer(), full)

// Each decision, then what changed since the full copy: the lease, its path's counters, the wake memory.
val lines = (0 until 3).map { i ->
    heddle.acquire(queued, queued, startedAt = i.toLong())
    Json.encodeToString(LocalHeddleDelta.serializer(), heddle.persistSince(full))
}

// Replaying the last line: decode the full copy, then apply that one delta to it.
val base = (LocalHeddle.decode(storedFull, Json) as RestoreResult.Restored).snapshot
val replayed = LocalHeddle.decodeDelta(base, lines.last(), Json)
check(replayed is RestoreResult.Restored && replayed.snapshot == heddle.persist())
```

Applied to its full snapshot, a delta gives back exactly what `persist` would
have returned at that moment: the books, the open leases, the memory of who was
quiet, the agent count and the tree. So `restore` takes it like any snapshot.

Take every delta against the latest full snapshot, never against another
delta. A replay then reads two things, however long the log. A delta grows with
what changed since its full snapshot, so start a fresh one when the deltas get
large.

A delta is saved in the same two-item list as a snapshot, with a version line
of its own: `LocalHeddleDelta.FORMAT_VERSION`. `decodeDelta` gives the same
three answers as `decode`. Each delta names the full snapshot it was taken
against, so a delta paired with any other snapshot is refused as `Corrupt`: an
older one from the same engine, one from before a restart, or one from another
engine altogether.

## How fair is it?

Over time, each lane gets its weight's share of the time while it has work
queued, and the check is one call away: compare `entitlement` with what each lane
was really charged. Three limits come with that promise, stated plainly.

- **Per fork, not end to end.** Each fork in the tree keeps its own children close
  to their weights. A lane deep in the tree inherits the small gaps of every fork
  above it.
- **Estimates steer order.** A lease counts at its estimate until it completes.
  So a lane that always guesses low looks cheaper while its builds run, and wins
  turns it should not. A lane that always guesses high loses turns the same way.
  The charge is corrected at `complete`, but a pick already made stays made.
- **A sibling's refund.** Say web has a build running that reserved more than
  it will use when mobile goes quiet. If that
  build finishes early while mobile is away, its unused minutes come back to web
  after mobile's place was measured, and mobile returns owed a little more than
  it is. That one came with the clock, and was accepted as the price of fixing
  short bursts. A build of mobile's own that straddles its quiet spell is fine: its
  refund lands on mobile, where it belongs.

The last two shrink as estimates get closer to the truth, so:

- **Set `defaultReservation` at or a little below a typical build**, not the
  worst case. A small default favours lanes whose builds run long; a large
  one penalises them.
- **Pass a `reservation` when you know better**, such as the lane's last build
  time, as the Mac agent above does.
- **Know where the quiet-spell effect lives.** It needs a lane that goes quiet
  while a sibling's build still runs. A lane that always has work queued never
  meets it. A build that runs past its estimate hands nothing back, so it adds
  nothing either.

Both are known gaps, accepted as a bound and measured by a benchmark. The
cancel is not a gap: `cancel` is for work that never ran, and
work that held its slot settles with `complete`.
[What it does not promise](heddle-local-turns.md#what-it-does-not-promise) gives
the arithmetic and the measured sizes.

The promise also asks one thing of you: **cancel only a build that never ran.**
A `cancel` charges nothing, so a build that ran and was then cancelled is free
time, and the other teams pay for it. A team that is always busy and cancels
one build in four takes 4/7 of the agents where its share is half. Settle a
build that ran with `complete` and the time it took, even when it failed.

One more thing before you wire it in: the engine is not thread-safe, so call it
from one place at a time. [How the next turn is chosen](heddle-local-turns.md)
covers that, and states the rule exactly, works the first eight builds by hand,
and gives the measured numbers, the limits and what to check on your own engine.
