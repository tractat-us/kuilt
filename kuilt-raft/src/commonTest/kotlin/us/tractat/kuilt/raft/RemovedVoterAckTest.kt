package us.tractat.kuilt.raft

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The ack of a voter that is being removed can be the one that commits the joint entry. The leader then
 * appends the closing entry, which drops everything it tracked about that voter, while it is still
 * handling the voter's ack (#4662).
 */
class RemovedVoterAckTest {

    /** Going from two voters to one always takes the removed voter's ack: the old side needs both. */
    @Test
    fun aLeaderLeftAloneGoesOnLeading() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 2)
        val leader = sim.awaitLeader()
        val id = sim.nodes.entries.first { it.value === leader }.key

        val settled = leader.changeMembership(ClusterConfig(voters = setOf(id)))
        val entry = leader.propose(byteArrayOf(1))
        sim.settle()

        assertAll(
            { assertEquals(setOf(id), settled.voters, "the change completed") },
            { assertEquals(entry.index, leader.commitIndex.value, "and the leader still commits") },
        )
    }
}
