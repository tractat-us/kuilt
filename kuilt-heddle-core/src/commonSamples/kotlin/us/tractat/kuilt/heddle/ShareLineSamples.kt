package us.tractat.kuilt.heddle

/**
 * Show every group's share of the pool on one table: read one line, then look each row up. A
 * team's share is what its own lanes are owed between them, and a team with nothing queued is
 * owed nothing, so the rest of the pool splits its part.
 */
@Suppress("unused")
internal fun sampleShareLine() {
    val tree = draft("pool") {
        group("research", Weight.of(2)) {
            lane("gpu", Weight.of(3))
            lane("cpu")
        }
        lane("ops")
        lane("docs")
    }
    val pool = tree.groupId()
    val research = tree.groupId("research")
    val gpu = tree.groupId("research", "gpu")
    val cpu = tree.groupId("research", "cpu")
    val ops = tree.groupId("ops")
    val docs = tree.groupId("docs")
    val (heddle, booted) = LocalHeddle.fromTopology(tree, LocalPolicy(defaultReservation = 1L), epoch = 0L)
    check(booted.refusals.isEmpty())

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
}

/**
 * Show how far each lane stands from its share: a lane just served reads below zero, the lane it
 * went ahead of reads what it is owed, and a lane back from idle starts level with the rest.
 */
@Suppress("unused")
internal fun sampleShareLineLag() {
    val tree = draft("pool") {
        lane("web")
        lane("mobile")
        lane("docs")
    }
    val pool = tree.groupId()
    val web = tree.groupId("web")
    val mobile = tree.groupId("mobile")
    val docs = tree.groupId("docs")
    val (heddle, booted) = LocalHeddle.fromTopology(tree, LocalPolicy(defaultReservation = 1L), epoch = 0L)
    check(booted.refusals.isEmpty())
    heddle.reconcileCapacity(totalSlots = 2L)
    val both = setOf(web, mobile)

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
}

/**
 * Show what each lane holds and has had beside its siblings, and what the scheduler forgave it: a
 * lane back from idle has had nothing, yet is owed nothing either, because the history it slept
 * through is forgiven rather than owed.
 */
@Suppress("unused")
internal fun sampleShareLineHad() {
    val tree = draft("pool") {
        lane("web")
        lane("mobile")
        lane("docs")
    }
    val web = tree.groupId("web")
    val mobile = tree.groupId("mobile")
    val docs = tree.groupId("docs")
    val (heddle, booted) = LocalHeddle.fromTopology(tree, LocalPolicy(defaultReservation = 1L), epoch = 0L)
    check(booted.refusals.isEmpty())
    heddle.reconcileCapacity(totalSlots = 4L)
    val both = setOf(web, mobile)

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
    // The identity behind them all, lag = share_ℓ · (N + F) − c − forgiven, from the line's own
    // reads: c is committed, N its sum over the lanes (4), and F their forgiven summed (2).
    val committed = all.map { checkNotNull(joined.committed(it)) }
    val forgiven = all.map { checkNotNull(joined.forgiven(it)) }
    val n = committed.fold(Rational.ZERO, Rational::plus)
    val f = forgiven.fold(Rational.ZERO, Rational::plus)
    check(n == Rational.of(4L) && f == Rational.of(2L))
    check(joined.had(web) == checkNotNull(joined.committed(web)) / n)
    val owed = checkNotNull(joined.shareAmongSiblings(web))
    check(joined.lag(web) == owed * (n + f) - checkNotNull(joined.committed(web)) - checkNotNull(joined.forgiven(web)))
}

/**
 * Show owed and had on one basis per row: among siblings, or of the whole pool. Mixing the two
 * makes a lane that is exactly on its share look three times ahead of it.
 */
@Suppress("unused")
internal fun sampleShareLineBases() {
    val tree = draft("pool") {
        group("team") {
            lane("web", Weight.of(2))
            lane("mobile")
        }
        lane("ops", Weight.of(2))
    }
    val pool = tree.groupId()
    val team = tree.groupId("team")
    val web = tree.groupId("team", "web")
    val mobile = tree.groupId("team", "mobile")
    val ops = tree.groupId("ops")
    val (heddle, booted) = LocalHeddle.fromTopology(tree, LocalPolicy(defaultReservation = 1L), epoch = 0L)
    check(booted.refusals.isEmpty())
    heddle.reconcileCapacity(totalSlots = 9L)
    val all = setOf(web, mobile, ops)

    // Every lane gets exactly its weight's part: web 2 and mobile 1 of the team's 3, ops 6 of 9.
    repeat(2) { check(heddle.acquire(all, eligible = setOf(web), startedAt = 0L) is AcquireOutcome.Acquired) }
    check(heddle.acquire(all, eligible = setOf(mobile), startedAt = 0L) is AcquireOutcome.Acquired)
    repeat(6) { check(heddle.acquire(all, eligible = setOf(ops), startedAt = 0L) is AcquireOutcome.Acquired) }
    val line = heddle.shareLine(all)

    // Read across bases, web looks far ahead: owed 2/9 of the pool, yet it had 2/3.
    check(line.share(web) == Rational.of(2L, 9L) && line.had(web) == Rational.of(2L, 3L))
    // On one basis it is level. Among its siblings: owed 2/3, had 2/3.
    check(line.shareAmongSiblings(web) == Rational.of(2L, 3L))
    // Of the whole pool: owed 2/9, had 2/9, which is its had times the team's 1/3.
    check(line.hadOfPool(web) == Rational.of(2L, 9L) && line.hadOfPool(team) == Rational.of(1L, 3L))
    // Of the pool, the lanes' hads add up to their parent's, as their shares do.
    check(checkNotNull(line.hadOfPool(web)) + checkNotNull(line.hadOfPool(mobile)) == line.hadOfPool(team))
    check(line.hadOfPool(pool) == Rational.ONE && line.shareAmongSiblings(pool) == null)
    // Level on its share with nothing forgiven, so no lag either way.
    check(line.lag(web) == Rational.ZERO && line.lag(ops) == Rational.ZERO)
}
