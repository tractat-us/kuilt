# Is it fair right now?

The research team was promised two thirds of the GPU pool. Its lead looks at
the dashboard on a Tuesday afternoon and wants three answers. What is research
owed right now? How far is it from that? And if a job is waiting, why?

Heddle answers all three from one read of the engine, for every group in the
tree at once, so a table can show a row per team. The answers are exact
fractions, never rounded, and asking moves nothing. That makes them good
evidence for an audit as well as for a status page.

> **Beta.** This engine is built and heavily tested, and its API can still change.

This page assumes the engine from [Fair share in one program](heddle-local.md).
Every code block is quoted from a compiled sample, and every result it shows is
checked when the sample runs. Each sample builds its own small tree, named
above its block.

## What each group is owed

A research group, at weight 2, splits its share between a `gpu` lane at weight
3 and a `cpu` lane. Beside it sit an `ops` lane and a `docs` lane. Docs has
nothing queued:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/ShareLineSamples.kt#sampleShareLine -->

```kotlin
// Docs has nothing queued, so research (weight 2) and ops (weight 1) split the pool 2 : 1.
val queued = setOf(gpu, cpu, ops)
val line = heddle.shareLine(queued)
check(line.share(pool) == Rational.ONE)
check(line.share(research) == Rational.of(2L, 3L))
check(line.share(ops) == Rational.of(1L, 3L))
check(line.share(docs) == Rational.ZERO)
// Research's share is its lanes' entitlements of one slot, added up.
check(line.share(gpu) == heddle.entitlement(gpu, queued, totalSlots = 1L))
check(line.share(research) == heddle.entitlement(gpu, queued, 1L) + heddle.entitlement(cpu, queued, 1L))

// With nothing queued anywhere, nothing competes, and even the pool is owed nothing.
check(heddle.shareLine(emptySet()).share(pool) == Rational.ZERO)
```

`shareLine(waiting)` takes one reading of the tree, a **share line**, and
`share(group)` looks up any group in it: a lane, a team, or the whole pool. A
share is a fraction of the pool. It is the group's weight over the weights of
the siblings that are **competing**, times its parent's share, and so on up to
the top. A sibling competes when work it could run is queued beneath it, so
docs, with nothing queued, takes nothing and is owed nothing. Its part goes to
the others.

`entitlement` answers the same question for one lane, as a number of slots. A
team's share is its lanes' entitlements added up, and the line saves the page
doing that sum.

A ceiling is all or nothing here. A group at its `maxConcurrent` limit
competes for nothing and is owed `0`. One below the limit is owed its whole
weight's share, even when that is more than it has room to run. So a share is
what the weights promise, not a cap on what a group may use. The pick itself
treats a capped group more kindly than the line does: it keeps the group's
place at its parent, so the slot its own lease frees comes back to it, and it
returns close to level when the ceiling lifts.

## How far each group is from its share

Three lanes of equal weight, `web`, `mobile` and `docs`. Web and mobile both
have work queued, but the only free slot can run web's:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/ShareLineSamples.kt#sampleShareLineLag -->

```kotlin
// Both wait, but this slot can run only web: web takes one unit, half a unit past its share.
check(heddle.acquire(both, eligible = setOf(web), startedAt = 0L) is AcquireOutcome.Acquired)
val line = heddle.shareLine(both)
check(line.lag(web) == Rational.of(-1L, 2L))
check(line.lag(mobile) == Rational.of(1L, 2L))
// Docs has nothing queued and the pool has no siblings: neither stands anywhere.
check(line.lag(docs) == null && line.lag(pool) == null)

// explain reads the same distance: web's side stands half a unit past the front.
val why = heddle.explain(web, waiting = both, eligible = both)
check(why is WaitExplanation.BehindAtLevel && why.nextChild == mobile)
check(checkNotNull(why.frontWide).toDouble() - checkNotNull(why.leafSideVirtualServiceWide).toDouble() == -0.5)

// Docs was idle all along. Queued now, it joins at the front: owed nothing, owing nothing.
check(heddle.shareLine(setOf(web, mobile, docs)).lag(docs) == Rational.ZERO)
```

`lag(group)` is how far a group stands from its share, in units of service,
the same unit you charge in. **Positive means it is owed that much; negative
means it has had that much more than its share.** Web took one unit where an
even split of it would give each half, so web reads `−1/2` and mobile `+1/2`.
Across one parent's competing children the lags always add up to zero: what
one is ahead, the others are behind between them.

The lag agrees with `explain`. Where `explain` says a lane is behind at some
group, the distance between its two numbers there, times the weight, is the
lag. And docs, back from idle, reads `0`: it neither owes for the time it sat
out nor is owed it.

A lag is `null` where there is no distance to read: the top of the tree, a
group that is not competing, and the children of a group where no pick can be
made, because its weights fail the weight budget or a step would pass the
position limit. Those children still have a share.

## What each group has had, and what was forgiven

A lag is a conclusion. An auditor wants the working too: what each group has
actually had, and what the scheduler chose not to count. Same three lanes,
now with four leases open:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/ShareLineSamples.kt#sampleShareLineHad -->

```kotlin
// Both wait, but three slots can run only web and one only mobile. The leases stay open: an
// open reservation counts as had.
repeat(3) { check(heddle.acquire(both, eligible = setOf(web), startedAt = 0L) is AcquireOutcome.Acquired) }
check(heddle.acquire(both, eligible = setOf(mobile), startedAt = 0L) is AcquireOutcome.Acquired)
val line = heddle.shareLine(both)
check(line.committed(web) == Rational.of(3L) && line.committed(mobile) == Rational.ONE)
check(line.had(web) == Rational.of(3L, 4L) && line.had(mobile) == Rational.of(1L, 4L))
check(line.forgiven(web) == Rational.ZERO && line.forgiven(mobile) == Rational.ZERO)
// Nothing forgiven, so lag is the siblings' total times owed among siblings less had:
// 4 × (1/2 − 3/4) = −1.
check(line.lag(web) == Rational.of(-1L))

// Docs queues after sitting out four units. It has had none of them, and the two units it would
// stand behind the front are forgiven, so it lands at the front rather than behind it.
val all = setOf(web, mobile, docs)
val joined = heddle.shareLine(all)
check(joined.had(docs) == Rational.ZERO && joined.forgiven(docs) == Rational.of(2L))
check(joined.lag(docs) == Rational.ZERO)
```

- **`committed`** is what a group holds, in units: everything handed down to
  it and not handed back, spent or not. An open lease counts from the moment
  it is granted, at its estimate.
- **`had`** is that as a fraction of what its competing siblings hold between
  them. Web holds 3 of the 4 units, so it has had `3/4`.
- **`forgiven`** is history the scheduler does not charge. When docs comes
  back from idle it would stand two units behind, so those two units are
  forgiven and it starts level. A brand-new group is seated level the same
  way. This is the rule that stops a team that sat idle from coming back owed
  a pile of turns.

The three tie to the lag exactly. With `N` the siblings' `committed` added up,
`F` their `forgiven` added up, and `w / Σw` the group's weight over its
competing siblings' weights:

```text
lag = (w / Σw) · (N + F) − committed − forgiven
```

Every term is a public read of the same line, so a page, or an auditor's
script, can check the identity row by row. The sample does exactly that.

**The window is the group's current edge.** The count starts when the group
was attached to its parent, and starts again when its weight changes, since
a new weight is a new edge in the books. So two siblings attached at different
times are counted over different windows, and one attached late reads a
smaller `had` though neither may be owed anything. Read `lag` for "is it
behind"; read `had` for "what did it get since it last changed".

## Compare like with like

There are two ways to state a fraction, and mixing them misleads. A team at
weight 1 splits its share between `web`, at weight 2, and `mobile`. Beside the
team is `ops`, at weight 2. Every lane has had exactly its weight's part:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/ShareLineSamples.kt#sampleShareLineBases -->

```kotlin
// Read across bases, web looks far ahead: owed 2/9 of the pool, yet it had 2/3.
check(line.share(web) == Rational.of(2L, 9L) && line.had(web) == Rational.of(2L, 3L))
// On one basis it is level. Among its siblings: owed 2/3, had 2/3.
check(line.shareAmongSiblings(web) == Rational.of(2L, 3L))
// Of the whole pool: owed 2/9, had 2/9, which is its had times the team's 1/3.
check(line.hadOfPool(web) == Rational.of(2L, 9L) && line.hadOfPool(team) == Rational.of(1L, 3L))
// Of the pool, the lanes' hads add up to their parent's, as their shares do.
check(checkNotNull(line.hadOfPool(web)) + checkNotNull(line.hadOfPool(mobile)) == line.hadOfPool(team))
```

Pick one basis for each pair of columns, and never divide one read by another
in the page:

| | Owed | Had |
|---|---|---|
| Among its siblings | `shareAmongSiblings(group)` | `had(group)` |
| Of the whole pool | `share(group)` | `hadOfPool(group)` |

`hadOfPool` multiplies each level's `had` up the tree, the way `share`
multiplies each level's weight fraction. It is not one group's units over a
pool-wide total, because each level counts over its own window, and that ratio
could put a child ahead of its own parent. The product keeps the tree
consistent: no child reads more than its parent.

## Why every waiting group is waiting

The last column on the dashboard is the reason. `explain` gives it for one
lane, and plays the whole pick to do so. For a table, take one **wait line**
and look each row up. A `users` group attaches one child per user, and
beside it sits a `nightly` lane this slot cannot run:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/WaitLineSamples.kt#sampleWaitLine -->

```kotlin
// Everyone is queued, but this slot cannot run the nightly build.
val queued = users.toSet() + nightly
val runnable = users.toSet()
val line = heddle.waitLine(waiting = queued, eligible = runnable)
val table = queued.associateWith { line.explain(it) }

check(table.getValue(nightly) == WaitExplanation.NotEligible)
// One user goes next; the others are behind at the users group, which the pick goes into.
val next = users.single { table.getValue(it) == WaitExplanation.WouldBePickedNext }
check(users.filter { it != next }.all { (table.getValue(it) as WaitExplanation.BehindAtLevel).parent == tree.groupId("users") })
// Each row is the answer a single explain gives.
check(queued.all { table.getValue(it) == heddle.explain(it, queued, runnable) })
check((heddle.acquire(queued, runnable, startedAt = 0L) as AcquireOutcome.Acquired).lease.leaf == next)
```

Each row is exactly the answer `explain` would give for that lane, reason for
reason, and the next real `acquire` agrees with it. The line plays the pick
once, the first time a row needs it, and shares it across the rows.
[Explaining a wait](heddle-local-explain.md) lists every reason and turns each
into words a person can read.

## What these numbers promise, and what they do not

For an audit, here is what you can lean on.

- **Exact.** Every share, lag, had and forgiven is an exact fraction over
  64-bit whole numbers. Nothing is rounded, so two readers of the same state
  get the same digits on every platform.
- **A reading, not a feed.** A line keeps what it read when it was taken, so
  it answers the same however the engine moves on, and any number of threads
  may read it at once. Take a new one when the waiting set or the tree
  changes, and after any lease if you show `lag` or `had`.
- **The same arithmetic as the picks.** A line reads the positions the next
  pick would read, after the same seating of newcomers and wakers. That is why
  `lag` agrees with `explain`.
- **Fair per fork.** Each group's children are held near their weights. A
  lane deep in the tree inherits the small gaps of every fork above it, so
  read `lag` level by level rather than expecting a deep lane's whole-pool
  `had` to match its `share` exactly.
- **Estimates count until they settle.** An open lease is counted at its
  estimate. A team that guesses low looks cheaper while its work runs, and the
  charge is corrected when the lease completes. The sizes of that effect are
  in [What it does not promise](heddle-local-turns.md#what-it-does-not-promise).
- **A row can throw on its own.** A share too fine to fit a 64-bit fraction
  throws `ArithmeticException` for that row alone, and the rest of the table
  still reads.

A screen holding only a saved snapshot asks the same questions with no
engine: `LocalHeddleSnapshot.view(policy)` answers `shareLine` and `waitLine`
as the engine that took it would have, as
[On a screen with no engine](heddle-local-preview.md#on-a-screen-with-no-engine)
shows for previews.
