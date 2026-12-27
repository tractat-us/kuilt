# Module kuilt-crdt-test

**A test kit that checks a shared data type merges the same way on every device.**

Picture three phones editing one shopping list while offline. Later they swap changes, in whatever
order the network allows. When the dust settles, all three must show the same list. A data type
that gets this wrong only shows it now and then, on one ordering out of many, so a hand-written
test that tries one ordering rarely catches it.

This module tries them all. You describe your type once: where it starts, the operations it
allows, and how to encode it. The kit then plays out many random histories on several replicas,
delivers the changes in every order, and fails if any two replicas end up different. It also checks
that equal states encode to the same bytes, so two devices comparing a hash of their state agree.

kuilt binds every one of its own replicated types to this kit, and a type you write yourself binds
the same way, from your own `commonTest`.

## Binding a type

Subclass `LatticeLawSuite` and return a `LatticeLawHarness` from `newHarness()`. Its `alphabet`
block declares the operations: each `op` names one and says whether it adds something
(`OpKind.ASSERT`) or takes something back (`OpKind.RETIRE`). `VacuityFloors` sets how much of the generated history must actually exercise
the type, so a binding whose operations mostly do nothing fails instead of passing quietly. A
type that can forget history it no longer needs subclasses `CompactableLatticeLawSuite` and
supplies a `CrdtCompactor`.

The kit also tries every short sequence of your operations, so a failure there is the shortest one.
The more operations you declare, the shorter those sequences get. If they become too short to
contain a critical shape (a sequence the type must survive, such as add, remove, add), the test
fails. Allow a longer search with `exhaustiveTripleBudget`, or record why it stops early with
`exhaustiveSearchStopsShort`.

<!-- verbatim from kuilt-crdt-test/src/commonTest/kotlin/us/tractat/kuilt/conformance/lattice/GCounterConvergenceTest.kt#GCounterConvergenceTest -->
```kotlin
internal class GCounterConvergenceTest : LatticeLawSuite<GCounter>() {
    override fun newHarness(): LatticeLawHarness<GCounter> = LatticeLawHarness(
        initial = GCounter.ZERO,
        // Grow-only: no RETIRE op exists, so `defaultCriticalShapes` yields none. That is the
        // honest reading — there is nothing to retire and re-assert.
        alphabet = {
            op("inc", OpKind.ASSERT) { state, replicaIndex, random ->
                val replica = ReplicaId("R$replicaIndex")
                state.piece(state.inc(replica, by = random.nextLong(1L, 6L)))
            }
        },
        // No RETIRE op, for the reason argued above — an increment is never taken back.
        floors = VacuityFloors.NOTHING_TO_RETIRE,
        serializer = GCounter.serializer(),
        replicaCount = 3,
        opsPerReplica = 8,
    )
}
```

## Where it sits

The package is `us.tractat.kuilt.conformance.lattice`, the name it had when it lived in
`:kuilt-conformance`. It moved here so a module that only checks a lattice does not carry
identity, session, Raft and storage on its test classpath (#4132). `:kuilt-conformance` still
depends on this module through `api`, so code that reached the kit there compiles unchanged.

`QuiltedConformanceSuite` followed it (#4158). It is the smaller check: a binding hands it a few
sample values, and it asserts that joining them is associative, commutative and idempotent, and
yields their least upper bound. It kept its package, `us.tractat.kuilt.conformance`, so an import
written against `:kuilt-conformance` still resolves.

Its main dependencies are `:kuilt-crdt` and kotlin-test, and nothing else may join them: every
binding's test classpath inherits whatever this module depends on.
