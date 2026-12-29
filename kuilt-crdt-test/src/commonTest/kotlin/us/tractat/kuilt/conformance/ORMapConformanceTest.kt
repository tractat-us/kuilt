package us.tractat.kuilt.conformance

import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/** ORMap is the add-wins map lattice — it obeys every law. */
internal class ORMapConformanceTest : QuiltedConformanceSuite<ORMap<String, GSet<String>>>() {
    private val a = ReplicaId("A")
    private val b = ReplicaId("B")
    private val c = ReplicaId("C")

    private val base = ORMap.empty<String, GSet<String>>()
    private val withVotes = base.piece { it.put(a, "votes", GSet.of("ann")) }
    private val votesRetired = withVotes.piece { it.remove("votes") }

    /**
     * C puts the key back after A retired it — and puts it back with a set that **does not hold
     * A's member**. A set that held it would make a dropped contribution indistinguishable from a
     * kept one, because the join is the union either way; another member makes the difference
     * visible. Against the pre-#2099 `ORMap` this one sample finds 12 associativity
     * violations where the other five find none.
     */
    private val votesReAsserted = votesRetired.piece { it.put(c, "votes", GSet.of("cat")) }

    private val withVotesAndPoll = withVotes.piece { it.put(b, "poll", GSet.of("yes")) }

    override fun samples(): List<ORMap<String, GSet<String>>> = listOf(
        base,
        withVotes,
        votesRetired,
        withVotesAndPoll,
        withVotesAndPoll.piece { it.remove("poll") },
        votesReAsserted,
    )

    override val retirementIsMeaningful: Boolean get() = true

    override fun retirementReAssertion(): RetirementReAssertion<ORMap<String, GSet<String>>> =
        RetirementReAssertion(
            subject = """key "votes"""",
            asserted = withVotes,
            retired = votesRetired,
            reAsserted = votesReAsserted,
            shows = { "votes" in it.keys },
        )
}
