package us.tractat.kuilt.raft

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * More runs of [ReplicationChaosTest], on the target where they are quick.
 *
 * Each run has the time limit of a test to itself, and a failure names its seed. All of them under one limit took longer than
 * that on a slow machine, and nobody could tell that from a run that had stopped.
 */
class ReplicationChaosJvmTest {
    @Test
    fun aLinkThatLosesMessages() = chaosRuns(1..24, keepsOrder = true)

    @Test
    fun aLinkThatAlsoRepeatsMessagesAndMixesThemUp() = chaosRuns(1..24, keepsOrder = false)

    private fun chaosRuns(seeds: IntRange, keepsOrder: Boolean) {
        val saw = seeds.map { seed ->
            lateinit var counts: ChaosCounts
            try {
                raftRunTest { counts = chaosRun(seed, keepsOrder) }
            } catch (failure: AssertionError) {
                throw AssertionError("seed $seed: ${failure.message}", failure)
            }
            counts
        }
        assertAll(
            { assertTrue(saw.sumOf { it.commits } > 100 * saw.size, "rig: commits in each run: ${saw.map { it.commits }}") },
            { assertTrue(saw.sumOf { it.lost } > 100 * saw.size, "rig: messages lost in each run: ${saw.map { it.lost }}") },
            { assertTrue(saw.sumOf { it.restarts } > saw.size / 2, "rig: restarts in each run: ${saw.map { it.restarts }}") },
            { assertTrue(saw.all { it.installs > 0 }, "rig: snapshots installed in each run: ${saw.map { it.installs }}") },
        )
    }
}
