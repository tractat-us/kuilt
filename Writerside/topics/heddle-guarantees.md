# What Heddle promises

You are about to let Heddle decide whose work runs next, and somebody will
ask you whether it is fair, and whether the books can be trusted. This page
is the answer to hand them. Heddle makes two kinds of promise. The books
balance: no budget is made from nothing, spent twice, or lost. And the turns
are fair: each team gets the share it was promised, over time.

Each promise below says when it holds, including when the network splits, a
device restarts, or a device goes silent. Beside it is the test that fails if
it breaks, so you can read the test, or run it, rather than take our word.
The page ends with what Heddle does not promise, and with the claims no test
pins yet.

## How to read this page {id="reading"}

Each promise is one bold line, then when it holds, then the tests that pin
it: the class, then its functions. Find any of them with
`git grep "fun <function>"`. Most live in `kuilt-heddle/src/commonTest` or
`kuilt-heddle-core/src/commonTest`, and common tests run on every target
kuilt builds for: the JVM, Android, iOS, macOS and the browser. A test
marked **JVM** runs on the JVM only, and **Apple** on iOS and macOS only.

The same seed can take a different path on two targets if a test walks a
collection whose order depends on hashing. So coverage is the union of the
targets, never one of them. To run the lot on a Mac:

```bash
./gradlew :kuilt-heddle-core:allTests :kuilt-heddle:allTests
```

One family sits outside that build. A test whose class name ends in
`ConcurrencyTest` races real threads, and runs only when you pass
`-Pconcurrency.stress.tests=true`. The promises that rest on one say so.

## In one program {id="local"}

The single-program engine, `LocalHeddle`, has its promises written on the
pages that teach it, beside the numbers they rest on:

- [What these numbers promise](heddle-local-shares.md#what-these-numbers-promise-and-what-they-do-not):
  every share, lag and charge is an exact fraction, read with the same sums
  the next pick uses.
- [What it does not promise](heddle-local-turns.md#what-it-does-not-promise):
  fair per fork rather than exact across the tree, and how much a wrong
  estimate can move a share.
- [How fast, how fair](heddle-local-turns.md#how-fast-how-fair): the
  fairness bars the suite enforces, and the values it measures against them.
- [What the pool promises](heddle-local-pool.md#what-the-pool-promises): no
  slot lost to a cancel, and first come, first served within a lane.

[How Heddle is verified](heddle-verification.md) explains the methods behind
those pins: a second implementation that checks every pick, a pinned record
of picks that must match on every target, and seeded runs of thousands of
steps. The rest of this page is about the networked half, `:kuilt-heddle`,
where several peers share one budget.

## The books balance {id="books"}

- **Budget created equals budget held plus budget spent.** After any run of
  valid operations, and after merging copies that each saw only part of the
  other's updates.

  `EntitlementLedgerConservationTest`: `conservationHoldsAcrossRandomizedMutatorSequences`,
  `conservationHoldsUnderPartialDeliveryMerges`,
  `conservationHoldsAcrossRandomizedSequencesThatIncludeRelocation`

- **The same, on live nodes.** With a reservation still open while two peers
  merge.

  `HeddleNodeTest`: `globalConservationHoldsWithReservationInFlightAcrossMerge`

- **Spending past what you hold is refused, and changes nothing.** Always.

  `EntitlementLedgerConservationTest`: `overspendPastHoldingsRefusesAndLeavesStateUntouched`

- **Merging copies in any order, any number of times, gives one answer.**
  For every piece of the books.

  `EntitlementLedgerLawsTest`: `pieceIsIdempotent`, `pieceIsCommutative`,
  `pieceIsAssociative`, `applyingTheSameSetInAnyOrderConverges`

- **A message delivered twice is counted once.** Every frame doubled, both
  ways.

  `HeddleNodeTest`: `convergesUnderDuplicatedDelivery`

- **Peers holding the same books write the same bytes.** However they merged.

  `EntitlementLedgerCanonicalEncodingTest`: `peersThatMergedInDifferentOrdersAnnounceTheSameRoot`

The suite also plants faults on purpose and checks their size. When a peer
under-reports its final figures for a moved edge, the books break by exactly
the amount it under-reported, no more:
`EntitlementLedgerConservationTest.anUnderAckedLeafFinalBreaksConservationByExactlyTheUnderAckedAmount`.
A conservation check that cannot see a planted fault would prove nothing.

## Spending on one peer {id="spending"}

- **Completing one reservation twice charges it once.** On the node that made
  it. A reservation is not a durable receipt: a restart forgets it.

  `HeddleNodeTest`: `completeIsIdempotentHistoryRisesOnce`

- **A cost outside zero to the reserved maximum throws, and the reservation
  survives.** Always.

  `HeddleNodeTest`: `invalidActualCostDoesNotLeakEarmarkOrLoseReservation`

- **Budget set aside for a running job is never passed on.** Always.

  `HeddleNodeTest`: `scheduleNeverDelegatesEarmarkedUnits`

- **Advertised demand can steer budget, never authorize spending it.** Stale
  or expired demand included.

  `HeddleNodeTest`: `expiredDemandStopsSchedulingButNeverAuthorizesSpend`

- **A peer spends only its own holdings.** By construction: `reserve` takes no
  peer argument and draws only on the caller's own row. No test of its own;
  the conservation tests above would fail on a breach.

- **A refused `schedule` writes nothing.** `LifetimeExhausted` and
  `WeightBudget` alike.

  `HeddleNodeLifetimeTest`: `aScheduleAtTheWatermarkAnswersLifetimeExhaustedAndPublishesNothing`
  · `HeddleNodeTest`: `anOverBudgetSetMergedOnHealAnswersWeightBudgetAndWritesNothing`

## When the network splits {id="partition"}

- **Both sides keep spending what they hold, and the books converge when they
  meet.** Two peers granting apart, then healed.

  `HeddleNodeTest`: `partitionedPeersConvergeOnHealWithinBound`
  · `HeddleAcceptanceTest`: `twoSchedulersAcrossAPartitionConvergeAndConserve`

- **Every created unit is accounted for after the heal.** A three-peer
  governed cluster, past the old position ceiling.

  `HeddleAcceptanceTest`: `twoSchedulersAcrossAPartitionConvergeAndConserve`

- **A silent peer's budget is never taken by anyone else.** Silence of any
  length. It might still be spending.

  `HeddleNodeTest`: `crashedPeerEarmarksStrandedNoOtherHoldingsChange`

- **A silent peer is reported, not forgotten.** On `partitionEvents` and in
  `unreachable`.

  `HeddleNodeTest`: `silentPeerSurfacesOnPartitionEventsAndUnreachable`

- **Only the side holding a Raft majority can create budget.** Five voters
  split three to two.

  `HeddleControlPlaneTest`: `splitBrainMintImpossible`

## Fair across peers {id="fair-across-peers"}

While peers cannot see each other's updates, each can steer its own budget
among a parent's children, so the split can drift from the weights. Heddle
does not claim it stays exact. It claims a bound, and reports it:
`boundMetrics(parent)` answers three numbers that must stay ordered, the gap
seen now ≤ the bound from current holdings ≤ the worst case the settings
allow. The worst case is the number of peers times `maxHoldingsPerPeer`, plus
one quantum.

- **The three numbers stay ordered.** On both sides of a split, and after the
  heal.

  `HeddleAcceptanceTest`: `twoSchedulersAcrossAPartitionConvergeAndConserve`
  · `HeddleNodeTest`: `boundMetricsConsistentUnderAsymmetricDemand`

- **The gap seen is computed exactly.** Checked against a second
  implementation in arbitrary-precision arithmetic.

  `BoundMetricsOracleTest`: `observedDeviationMatchesExactArithmetic` (**JVM**)

- **With one scheduler and a settled view, the cluster picks exactly as the
  single-program engine.** Call for call. Both share one pick rule, so this
  pins the node's wiring; the rule itself is pinned
  [in one program](heddle-verification.md).

  `HeddleAcceptanceTest`: `oneGovernedSchedulerPicksAsLocalHeddleCallForCall`

- **A long-running parent keeps granting.** Weights as far apart as 60 to 1,
  past the old ceiling; picks compare the full 128-bit position.

  `HeddleAcceptanceTest`: `aParentWeightedSixtyThirtyTenOneRunsPastTheOldCeiling`
  · `HeddleNodeTest`: `aLongMixedWeightRunKeepsGrantingPastThePositionCeiling`
  · `LocalHeddleLongRunTest`: `aBusyParentPassesItsCeilingAndKeepsPickingFairly`

## Waiting for budget {id="waiting"}

The rules taught in [Waiting for budget on a peer](heddle-waiting.md).

- **`withReservation` charges the whole `maximumCost` when the block ends
  without settling.** Return, throw or cancel.

  `HeddleNodeWithReservationTest`: `aBlockThatReturnsWithoutSettlingIsChargedItsMaximum`,
  `aBlockThatThrowsIsChargedItsMaximumAndTheThrowGoesOn`

- **A cancel never drops a `withReservation`'s reservation.** It can drop one
  that `awaitReserve` handed back, across a dispatcher hop.

  `HeddleNodeWithReservationTest`: `aCancelAcrossADispatcherHopDropsAnAwaitReserveButNeverAWithReservation`

- **A timeout bounds only the wait; a call that timed out holds nothing.**
  Including a deadline that lands with the wake.

  `HeddleNodeAwaitReserveTest`: `aDeadlinePassedWhileQueuedLeavesNothingEarmarked`,
  `aDeadlineThatLandsWithTheWakeLeavesNothingEarmarked`
  · `HeddleNodeWithReservationTest`: `aWaitThatRunsOutNeverRunsTheBlock`

- **First come, first served at one leaf.** A later, smaller request does not
  jump the front.

  `HeddleNodeAwaitReserveTest`: `aLaterSmallerRequestDoesNotJumpTheHeadOfTheLine`

- **A waiter that leaves passes its turn on, and leaves nothing behind.**
  Cancelled while queued, or between its wake and its try, or timed out.

  `HeddleNodeAwaitReserveTest`: `aWaiterCancelledWhileQueuedLeavesNoTrace`,
  `aHeadCancelledBetweenItsWakeAndItsTryPassesTheTurnOn`,
  `aHeadThatTimesOutPassesTheTurnOn`

- **A closed node answers every waiter.** Its scope cancelled, or its
  connection torn.

  `HeddleNodeAwaitReserveTest`: `aClosedNodeAnswersItsWaitersAndEveryLaterCall`,
  `aTornSeamAnswersItsWaitersAndEveryLaterCall`

- **A waiter never reserves while a write holds a lock.** On any dispatcher,
  and that includes a governed node's control plane, which publishes its
  changes once it has let go of its own lock too. On dispatching and immediate
  dispatchers a waiter also runs only after the write that woke it has
  returned.

  `HeddleNodeAwaitReserveImmediateDispatcherTest`: `aScheduleOnTheNodesOwnThreadResumesTheWaiterOnlyAfterItReturns` (**JVM**)
  · `HeddleNodeAwaitReserveTest`: `aWaiterResumedInsideAScheduleReservesWithNoLockHeld`
  · `HeddlePublishesAfterEveryLockTest`: `aLedgerCollectorResumedByAControlApplyRunsWithNoLockHeld`

- **Under load, nothing is left set aside.** Many threads timing out at once.

  `AwaitReserveTimeoutStressTest`: `theTimedFormLeavesNothingBehind` (**JVM**, **Apple**)

- **A governed waiter waits for its own enroll.** Any other closed gate, a
  `depart` or an entry this peer cannot read, answers it and every queued
  waiter at once.

  `HeddleGovernedAwaitReserveTest`: `aWaiterQueuedBeforeEnrollmentIsServedOnceTheEnrollApplies`,
  `aDepartAnswersEveryQueuedWaiterAndALaterCallAtOnce`,
  `anUnreadableControlEntryAnswersEveryQueuedWaiterAndALaterCallAtOnce`

## Agreed changes {id="agreed-changes"}

The rules taught in [Changing the budget and the teams](heddle-changes.md).

- **Spending sends no consensus messages.** Even with a change waiting in the
  log.

  `HeddleControlPlaneTest`: `spendPathIssuesZeroConsensusMessages`

- **Two clashing reshapes are ordered, and the loser hears why.** Every peer
  reaches the same verdict.

  `HeddleControlPlaneTest`: `overlappingReshapesSerializeLoserSurfacesConflict`

- **Changes that do not clash do not wait on each other.**

  `HeddleControlPlaneTest`: `nonOverlappingReshapesCommitIndependently`

- **A verdict comes from the log, never from the gossiped books.** Even when
  gossip runs ahead of the log.

  `HeddleControlPlaneTest`: `gateIgnoresGossipMergedAheadState`
  · `HeddleWeightBudgetTest`: `aGovernedActivateDecidesOnTheLogNotOnTheGossipedLedger`

- **A mint retried after losing the leader mints once.**

  `HeddleControlPlaneTest`: `retryAfterLeadershipLossMintsExactlyOnce`

- **Mints from two runs of one peer never collide.** With a fresh
  `incarnation` each run.

  `HeddleControlPlaneTest`: `mintIdentitySurvivesRestartWithoutCollision`

- **A reused `incarnation` cannot touch any act but a mint.**

  `HeddleWriteGateApplyLoopTest`: `onlyAMintsKeyGoesWithoutTheNonce`
  · `HeddleReusedIncarnationTest`: `prepareIssuedBeforeReplayUnderAReusedIncarnationReachesEveryPeer`

- **A mint under a reused `incarnation` mints at most once.** Refused when the
  Raft node can tell runs apart; answered by the earlier entry when it cannot.

  `HeddleReusedIncarnationTest`: `identicalMintIssuedBeforeReplayUnderAReusedIncarnationIsRefused`,
  `differentMintIssuedAfterReplayUnderAReusedIncarnationIsRefused`,
  `identicalMintOverANodeThatCannotTellRunsApartIsAnsweredByTheEarlierEntry`

- **A peer cannot spend before its own enroll applies.** Every boot.

  `HeddleFenceTest`: `theBootGateRefusesWritesUntilSelfEnrollApplies`

- **The gate follows log order, not who returned first.** An older enroll
  cannot reopen a later depart, nor the reverse.

  `HeddleWriteGateOrderTest`: `olderEnrollmentCannotReopenLaterDeparture`,
  `olderDepartureCannotCloseLaterEnrollment`

- **An enroll that timed out still opens the gate when it applies.**

  `HeddleWriteGateApplyLoopTest`: `timedOutSelfEnrollThatAlreadyAppliedOpensTheGate`

- **Another peer, or an earlier run, cannot open this run's gate.**

  `HeddleWriteGateApplyLoopTest`: `thirdPartyEnrollOfThisReplicaDoesNotOpenTheGate`,
  `replayedEnrollFromAReusedIncarnationDoesNotOpenTheGate`

- **Only a peer can depart itself.**

  `HeddleRosterTest`: `departOfAnotherReplicaIsRefused`

- **Every peer derives the same list of who takes part.** From the same log
  prefix.

  `HeddleRosterTest`: `everyPeerDerivesTheIdenticalRosterFromTheSameLogPrefix`,
  `aPartitionedMinorityCannotShrinkTheRoster`

- **An unreadable entry stops the peer there, and nothing reopens it.** A
  newer version's entry, or bytes Heddle never wrote; a restart stops at the
  same entry.

  `HeddleControlLogFailClosedTest`: `anUnknownVersionStopsTheLogThereAndClosesTheGate`,
  `anEntryHeddleNeverWroteStopsTheLogThereAndClosesTheGate`,
  `aLaterEnrollIsRefusedAndCannotReopenTheGate`,
  `aRestartReplaysToTheSameActAndClosesAgain`

- **That stop is the same on every peer.** A real Raft cluster.

  `HeddleControlLogFailClosedTest`: `everyNodeOfARealClusterLatchesTheSameUnreadableAct`

- **A peer whose Raft is too old for the log stops writing and leaves nobody
  waiting.** It may write again only when the entry is gone, and has then
  missed nothing. The last test runs on a real Raft cluster.

  `HeddleNeedsUpdateTest`: `theGateClosesAndSaysThatAnUpdateIsNeeded`,
  `aDepartThatCommitsBehindTheEntryIsAnswered`,
  `everyoneWhoWaitsToReserveIsAnswered`,
  `aPeerThatComesBackWithSuchAnEntryIsClosedUntilTheOthersReplaceIt`

- **A mint in flight when the peer stops answers `Indeterminate`, not a
  refusal.**

  `HeddleControlLogFailClosedTest`: `aMintInFlightAtTheHaltIsNotARefusalButOneAfterItIs`

- **The log's byte format does not drift.** Checked-in bytes for every
  command.

  `HeddleControlLogCodecTest`: `everyCommandEncodesToItsGoldenTaggedBytes`,
  `everyControlCommandSubclassHasAVector`

- **A weight set a pick cannot do sums on is refused, at both front doors.**
  At `prepare`, at `activate`, and in a static node's starting tree.

  `HeddleWeightBudgetTest`: `aGovernedActivateThatPutsTheSiblingsOutOfTheBudgetIsRefused`,
  `anUngovernedActivateThatPutsTheSiblingsOutOfTheBudgetIsRefused`,
  `heddleStaticRefusesATopologyThatLeavesTheBudget`

## Bringing stranded budget home {id="recovery"}

- **`reconcile` clears a strand left by a raced retire, on every peer,
  creating nothing.**

  `HeddleControlPlaneTest`: `reconcileClearsRacedRetireStrandAcrossAllPeers`

- **A down enrolled peer holds the move up, and the strand stays put.** Until
  it returns, or departs.

  `HeddleFenceTest`: `anAbsentEnrolledPeerBlocksTheFenceAndTheStrandStaysStanding`

- **A move across two parents is refused.** Governed and static.

  `HeddleFenceTest`: `aReconcileAcrossACrossParentReparentIsRefused`
  · `HeddleNodeReconcileOwnTest`: `aRetiredEdgeFromAnotherParentIsRefused`

- **Static peers' own-row repairs join cleanly.** In any order, across a
  split.

  `HeddleNodeReconcileOwnPropertyTest`: `ownRowRepairsJoinCleanInAnyOrderAcrossAPartition` and `ownRowRepairsJoinCleanInTheOtherSeeds`

- **A refused repair changes nothing.**

  `HeddleNodeReconcileOwnTest`: `aRefusedMoveMarksNothing`

- **A repair from out-of-date figures leaves a late charge stranded.** A
  limit, not a promise: after a restart, repair only once caught up.

  `HeddleNodeReconcileOwnTest`: `aRepairFromStaleFinalsLeavesALateChargeStranded`

## What Heddle does not promise {id="not-promised"}

- **Taking back a silent peer's budget.** Nothing reclaims it, because a
  wrong reclaim would let two peers spend the same units. Its share waits
  until it returns. The `revocation` seam answers `NotShipped`:
  `HeddleControlPlaneTest.revocationSeamSpecifiedNotShipped`.
- **A cap on jobs running at once across peers.** Each peer's waiters wait on
  that peer's budget alone. A ceiling across peers is planned, not built.
- **Exact shares while peers cannot see each other.** Only the bound above.
- **Reservations that survive a restart.** A restart forgets them; their
  budget stays set aside on the peer that made them.
- **Mid-departure spending.** A `depart` that applies between a waiter's
  check of the gate and its reservation can still let that one waiter
  through, and a reservation taken before a departure can be completed after
  it. Stopping local work before `depart` is the caller's job.
- **Skipping an unreadable entry.** There is no override. Upgrade a group
  together, and give Heddle a Raft node of its own.
- **Waiting off the writer's stack on an unconfined dispatcher.** A waiter
  there can be answered inside the call that woke it, after that call has let
  go of every lock.

## Claims no test pins yet {id="unpinned"}

These are stated in the guide or the API docs, and are true as far as
reading the code goes, but no test in the normal build fails if they break.

- **A submit racing the peer's stop is always answered, and says whether it
  wrote.** Pinned only by
  `HeddleSubmitHaltRaceConcurrencyTest.aSubmitRacingTheHaltIsAlwaysAnsweredAndItsAnswerSaysWhetherItWrote`
  (**JVM**), a `ConcurrencyTest` outside the normal build. A test dispatcher
  cannot reach that window.
- **A peer spends only its own holdings.** Held by the shape of the API, as
  said above, with no test of its own.
- **The departure window above** is a known gap, not a promise, and no test
  reproduces it. `HeddleGovernedAwaitReserveTest.aWaiterIsNeverGrantedAfterTheDepart`
  pins the ordinary case, a waiter whose budget frees only after the depart.
- **A numeric fairness bar across peers.** The single-program engine has
  bars of 0.01 to 0.15 of share. The networked half pins only that the bound's
  three numbers stay ordered, not how close to the weights a run lands.
