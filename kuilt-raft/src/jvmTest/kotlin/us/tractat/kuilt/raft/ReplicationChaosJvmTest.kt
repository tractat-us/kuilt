package us.tractat.kuilt.raft

import kotlin.test.Test

/** More runs of [ReplicationChaosTest], on the target where they are quick. */
class ReplicationChaosJvmTest {
    @Test
    fun aLinkThatLosesMessages() = chaosRuns(3..24, keepsOrder = true)

    @Test
    fun aLinkThatAlsoRepeatsMessagesAndMixesThemUp() = chaosRuns(5..24, keepsOrder = false)
}
