package us.tractat.kuilt.crdt.refmodel

import kotlin.random.Random
import kotlin.test.Test
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/**
 * Dual-track test: runs [ORMap] (SUT) and [NaiveORMap] (reference model) in
 * lockstep across random operation sequences over 3 replicas, with random
 * pairwise merges interleaved with local put/remove ops. Asserts key-set and
 * per-key value equality at every step after every operation.
 *
 * Uses [ORMap]<String, [GSet]> as the SUT with [NaiveORMap]<String, [GSet]> as the
 * reference. Every put adds a member that no other put adds, so a lost write and a
 * kept one never look alike.
 *
 * A divergence is a real bug — the assertion captures seed + step + key detail.
 */
class ORMapDualTrackTest {

    @Test
    fun sutMatchesReferenceModelAcrossSeeds() {
        for (seed in 0L..63L) {
            runScenario(seed)
        }
    }

    private fun runScenario(seed: Long) {
        val random = Random(seed)
        val replicaIndices = listOf(0, 1, 2)
        val ids = replicaIndices.map { ReplicaId("R$it") }
        val sut = replicaIndices.map { ORMap.empty<String, GSet<Int>>() }.toMutableList()
        val ref = replicaIndices.map { NaiveORMap.empty<String, GSet<Int>>() }.toMutableList()

        repeat(50) { step ->
            val r = replicaIndices.random(random)
            val rId = ids[r]
            when (random.nextInt(0, 3)) {
                0 -> applyPut(sut, ref, r, rId, step, random)
                1 -> applyRemove(sut, ref, r, random)
                else -> applyMerge(sut, ref, r, replicaIndices, random)
            }
            assertAllReplicasMatch(sut, ref, replicaIndices, seed, step)
        }
    }

    private fun applyPut(
        sut: MutableList<ORMap<String, GSet<Int>>>,
        ref: MutableList<NaiveORMap<String, GSet<Int>>>,
        r: Int,
        rId: ReplicaId,
        step: Int,
        random: Random,
    ) {
        val key = "k-${random.nextInt(0, 3)}"
        val delta = GSet.of(step)
        sut[r] = sut[r].piece { it.put(rId, key, delta) }
        ref[r] = ref[r].put(rId, key, delta)
    }

    private fun applyRemove(
        sut: MutableList<ORMap<String, GSet<Int>>>,
        ref: MutableList<NaiveORMap<String, GSet<Int>>>,
        r: Int,
        random: Random,
    ) {
        // Sorted, not merely listed: `ORMap.keys` is a `HashMap`'s key set, whose iteration order
        // the JVM and Kotlin/Native do not agree on, so an unsorted draw makes this seed walk a
        // different sequence of removals per target (#2592). Nothing here rests on *which* key is
        // removed, but "seed 7 covers the remove-then-merge case" would be a target-local claim.
        val candidates = (sut[r].keys + ref[r].keys).sorted()
        if (candidates.isEmpty()) return
        val key = candidates.random(random)
        sut[r] = sut[r].piece { it.remove(key) }
        ref[r] = ref[r].remove(key)
    }

    private fun applyMerge(
        sut: MutableList<ORMap<String, GSet<Int>>>,
        ref: MutableList<NaiveORMap<String, GSet<Int>>>,
        r: Int,
        replicaIndices: List<Int>,
        random: Random,
    ) {
        val o = replicaIndices.filter { it != r }.random(random)
        sut[r] = sut[r].piece(sut[o])
        ref[r] = ref[r].merge(ref[o])
    }

    private fun assertAllReplicasMatch(
        sut: List<ORMap<String, GSet<Int>>>,
        ref: List<NaiveORMap<String, GSet<Int>>>,
        replicaIndices: List<Int>,
        seed: Long,
        step: Int,
    ) {
        for (i in replicaIndices) {
            val sutKeys = sut[i].keys
            val refKeys = ref[i].keys
            check(sutKeys == refKeys) {
                "Key-set divergence at seed=$seed step=$step replica=$i:\n" +
                    "  SUT.keys = $sutKeys\n" +
                    "  REF.keys = $refKeys"
            }
            for (k in sutKeys) {
                val sutVal = sut[i][k]
                val refVal = ref[i][k]
                check(sutVal == refVal) {
                    "Value divergence at seed=$seed step=$step replica=$i key=$k:\n" +
                        "  SUT[$k] = $sutVal\n" +
                        "  REF[$k] = $refVal"
                }
            }
        }
    }
}
