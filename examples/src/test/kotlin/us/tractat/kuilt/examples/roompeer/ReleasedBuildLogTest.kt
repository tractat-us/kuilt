package us.tractat.kuilt.examples.roompeer

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A released kuilt and this one keep one Raft log in one room (#4572). The room and its processes are those of [ReleasedBuildRoomTest], and the builds too.
 *
 * The logs are compared entry by entry, in bytes, and not move by move. Two members that give their apps the same moves can still have stored something else.
 */
class ReleasedBuildLogTest {
    @TestFactory
    fun theOtherBuildHostsAndThisOneIsTheGuest(): List<DynamicTest> = KuiltBuild.sharingARoom.map { other ->
        dynamicTest("$other hosts") { keepALog(host = other, guest = KuiltBuild.current, leadsFirst = "ann") }
    }

    @TestFactory
    fun thisBuildHostsAndTheOtherIsTheGuest(): List<DynamicTest> = KuiltBuild.sharingARoom.map { other ->
        dynamicTest("$other is the guest") { keepALog(host = KuiltBuild.current, guest = other, leadsFirst = "bob") }
    }

    /** What must turn the tests above red. The others skip the field, and store the entries without it. */
    @Test
    fun aGuestThatAddsAFieldToAnEntryHasAnotherLogThanTheOthers() =
        assertFailsOver("ann and bob have another entry at ", guest = "ADDS_A_FIELD_TO_AN_ENTRY")

    /** Carol comes in when the log is a snapshot by now. */
    @Test
    fun aGuestThatSendsNoSnapshotLetsNobodyCatchUp() = assertFailsOver("carol: waited for all to agree on the log as she comes in", guest = "SENDS_NO_SNAPSHOT")

    private fun assertFailsOver(what: String, guest: String) {
        val message = assertFailsWith<AssertionError> { keepALog(KuiltBuild.current, KuiltBuild.current, leadsFirst = "bob", breaks = guest) }.message.orEmpty()
        assertTrue(what in message.lineSequence().first(), message)
    }

    /**
     * Ann hosts, with Carol on the same kuilt, and Bob is the guest. Ann and Bob are the voters, and each of them leads in turn, the older one first. Whoever leads
     * takes a move of its own and one that the other forwards, and answers a read. Both make a snapshot. Then Carol comes in, first as a learner and then as a voter. She reads the snapshot and
     * what is behind it from that leader, makes a move and goes. Then the leader hands over.
     */
    private fun keepALog(host: KuiltBuild, guest: KuiltBuild, leadsFirst: String, breaks: String? = null) = RoomPeers().use { peers ->
        val shared = listOf("shared=log")
        val (ann, bob, carol) = peers.roomOfThree(host, guest, shared, shared + listOfNotNull(breaks?.let { "breaks=$it" }), shared)
        val everybody = listOf(ann, bob, carol)
        everybody.forEach { it.checkRuns("kuilt-raft") }
        everybody.forEach { it.does("start ann,bob") }
        val made = mutableListOf<String>()
        fun RoomPeerProcess.moves(move: String) {
            made += move
            peers.untilDone { does("move $move") }
        }

        val first = if (leadsFirst == "ann") ann else bob
        val second = listOf(ann, bob).single { it != first }
        for ((leader, other) in listOf(first to second, second to first)) {
            val turn = leader.id
            peers.leads(leader)
            leader.moves("$turn-leads")
            other.moves("${other.id}-forwards-to-$turn")
            peers.agree(listOf(ann, bob), "on both moves", made)
            peers.does(leader, "read")
            if (!leader.read.containsAll(made)) throw peers.failure("$turn read ${leader.read}, and the moves so far are $made")

            // Both voters, so that she needs one whoever leads by then.
            val voters = listOf(leader, other)
            voters.forEach { voter ->
                val end = voter.committed
                voter.does("snapshot")
                voter.until("its log to be a snapshot") { (voter.log?.floor ?: 0L) >= end }
            }
            peers.does(leader, "members ann,bob+carol")
            // The one that has to come from a snapshot is asked first. A guest that breaks a rule may keep her waiting, so that is not waited for that long.
            peers.agree(listOf(carol, ann, bob), "on the log as she comes in", made, if (breaks == null) peers.limit else BROKEN_SNAPSHOT)
            if (carol.log?.snapshot !in voters.map { it.log?.snapshot }) throw peers.failure("carol has a snapshot that no voter has")
            peers.does(leader, "members ann,bob,carol")
            carol.moves("carol-votes-with-$turn")
            peers.agree(everybody, "on her move", made)
            peers.does(leader, "members ann,bob")
            peers.agree(listOf(ann, bob), "that she is gone", made)
        }
        peers.leads(first)
        first.moves("the-last")
        peers.agree(listOf(ann, bob), "on the last move", made)
    }

    /** Whoever leads hands over to [next], until that one leads. */
    private fun RoomPeers.leads(next: RoomPeerProcess) = untilDone {
        next.until("somebody to lead") { all.any { it.leads } }
        if (!next.leads) all.firstOrNull { it.leads }?.does("hand-over ${next.id}")
        "${next.id} does not lead".takeUnless { next.leads }
    }

    /** [leader] does this as the leader. If the group chose another one meanwhile, it gets the office back first. */
    private fun RoomPeers.does(leader: RoomPeerProcess, command: String) = untilDone {
        leads(leader)
        leader.does(command)
    }

    /** Tries [step] until it has nothing more to say. On a slow machine that can take a few times. */
    private fun RoomPeers.untilDone(step: () -> String?) {
        var why: String? = null
        repeat(TRIES) { why = step() ?: return }
        throw failure("tried $TRIES times, and the last time: $why")
    }

    /** Until [these] have the same log, all of it committed, with all that was [made] in it. */
    private fun RoomPeers.agree(these: List<RoomPeerProcess>, what: String, made: List<String>, limit: Duration = this.limit) {
        these.forEach { peer ->
            peer.until("all to agree $what", limit, hopeless = { these.disagreement() }) {
                these.all { it.log?.end == peer.log?.end && it.committed == it.log?.end && it.moves.toSet() == made.toSet() }
            }
        }
        these.disagreement()?.let { throw failure(it) }
    }

    /** Two logs that differ in what is committed in both will never be the same. */
    private fun List<RoomPeerProcess>.disagreement(): String? = flatMap { a -> filter { it != a }.map { b -> a to b } }.firstNotNullOfOrNull { (a, b) ->
        val (one, other) = (a.log ?: return@firstNotNullOfOrNull null) to (b.log ?: return@firstNotNullOfOrNull null)
        val both = one.entries.keys.intersect(other.entries.keys).filter { it <= minOf(a.committed, b.committed) }
        both.sorted().firstOrNull { one.entries[it] != other.entries[it] }?.let { "${a.id} and ${b.id} have another entry at $it" }
    }

    private companion object {
        const val TRIES = 50

        /** A snapshot that comes is there well within a second. This one never is. */
        val BROKEN_SNAPSHOT = 15.seconds
    }
}
