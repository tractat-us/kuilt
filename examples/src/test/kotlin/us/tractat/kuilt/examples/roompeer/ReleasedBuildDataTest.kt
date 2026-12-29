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
 * A released kuilt and this one share data in one room (#4572): an `Rga` and an `LWWMap`, each in a `Quilter`. The room
 * and its processes are those of [ReleasedBuildRoomTest], and the builds too.
 *
 * To agree is not enough. Two builds that write the same state in other bytes agree, and then send each other whole
 * states for ever. So each test ends with rounds in which nobody writes, and nobody may send one, or a delta.
 */
class ReleasedBuildDataTest {
    @TestFactory
    fun theOtherBuildHostsAndThisOneIsTheGuest(): List<DynamicTest> = KuiltBuild.sharingARoom.map { other ->
        dynamicTest("$other hosts") { shareData(host = other, guest = KuiltBuild.current) }
    }

    @TestFactory
    fun thisBuildHostsAndTheOtherIsTheGuest(): List<DynamicTest> = KuiltBuild.sharingARoom.map { other ->
        dynamicTest("$other is the guest") { shareData(host = KuiltBuild.current, guest = other) }
    }

    /** What must turn the tests above red. This guest writes the entries of a map from the last key to the first. */
    @Test
    fun aGuestThatWritesAMapInAnotherOrderIsSentWholeStatesForEver() =
        assertFailsOver("map:sends-whole-states", guest = "WRITES_A_MAP_BACKWARDS")

    /** This one never says what it has. The others hold every delta back for it. */
    @Test
    fun aGuestThatSendsNoAckMakesTheOthersKeepTheirDeltas() =
        assertFailsOver("list:keeps-deltas,map:keeps-deltas", guest = "SENDS_NO_ACK")

    /** The others refuse all that this one writes to the map. */
    @Test
    fun aGuestThatAddsAFieldToAMapIsNotRead() = 
        assertFailsOver("it cannot read what another one writes", guest = "ADDS_A_FIELD_TO_A_MAP")

    /** This one cleans up, and nobody else can while it is there: they never learn what it has. */
    @Test
    fun aGuestThatSendsNoDeliveredLetsNobodyElseCleanUp() = assertFailsOver(ANN_CANNOT_CLEAN_UP, guest = "SENDS_NO_DELIVERED")

    /** It keeps what the others have cleaned up. */
    @Test
    fun aGuestThatIgnoresACleanUpKeepsWhatIsRemoved() = assertFailsOver(ANN_CANNOT_CLEAN_UP, guest = "IGNORES_CLEAN_UPS")

    @Test
    fun aGuestThatRepeatsADeltaForEverIsNoticed() = assertFailsOver("bob list:repeats-deltas,map:repeats-deltas", guest = "REPEATS_A_DELTA")

    private fun assertFailsOver(what: String, guest: String) {
        val message = assertFailsWith<AssertionError> { shareData(KuiltBuild.current, KuiltBuild.current, breaks = guest) }.message.orEmpty()
        assertTrue(what in message.lineSequence().first(), message)
    }

    /**
     * Ann hosts, with Carol on the same kuilt, and Bob is the guest. All three write at once, Ann and Bob each lose a
     * delta. Bob then cleans up what everybody has seen removed, and Ann does so after him, each of them alone. A guest that
     * [breaks] a rule may spoil only what Ann does, so her turn is not waited for that long.
     */
    private fun shareData(host: KuiltBuild, guest: KuiltBuild, breaks: String? = null) = RoomPeers().use { peers ->
        val shared = listOf("shared=data")
        val (ann, bob, carol) = peers.roomOfThree(host, guest, shared, shared + listOfNotNull(breaks?.let { "breaks=$it" }), shared)
        val everybody = listOf(ann, bob, carol)
        everybody.forEach { peer -> listOf("kuilt-quilter", "kuilt-crdt").forEach(peer::checkRuns) }
        val written = everybody.flatMap { peer -> listOf("${peer.id}-1", "${peer.id}-2") } + listOf("ann-3", "ann-4", "bob-3")

        everybody.forEach { peer ->
            peer.tell("add ${peer.id}-1")
            peer.tell("add ${peer.id}-2")
            peer.tell("set ${peer.id}=here")
            peer.tell("set last=${peer.id}")
        }
        listOf(ann, bob).forEach { peer ->
            peer.tell("lose")
            peer.tell("add ${peer.id}-3")
            peer.until("its delta to be lost") { "lost delta" in peer.said }
        }
        // Ann's next delta shows that one is missing. Bob writes nothing more, so only a round can show it.
        ann.tell("add ann-4")
        peers.agree("on all that was written") { it.elements.toSet() == written.toSet() && it.map.orEmpty().count { c -> c == '=' } == 4 }

        listOf(bob, ann).forEachIndexed { turn, cleaner ->
            val left = written.size - turn - 1
            ann.tell("remove-last")
            peers.agree("that an element is gone") { it.elements.size == left }
            cleaner.tell("purge")
            val patience = if (cleaner == ann && breaks != null) BROKEN_CLEAN_UP else peers.limit
            peers.agree("that ${cleaner.id} took it out of the log", patience) { it.kept == left }
            // Else the next clean-up could be this one's.
            cleaner.tell("rest")
            cleaner.until("its rest") { "rests " in cleaner.said }
        }
        everybody.forEach { it.tell("add ${it.id}-5") }
        peers.agree("on what came after the clean-up") { peer -> everybody.all { "${it.id}-5" in peer.elements } }

        // The first rounds are for what is still on its way.
        repeat(2) { turn ->
            everybody.forEach { it.tell("rounds $ROUNDS") }
            everybody.forEach { peer -> peer.until("its quiet rounds") { peer.rounds.size > turn } }
        }
        val loud = everybody.filter { it.rounds.last() != "quiet" }
        if (loud.isNotEmpty()) throw peers.failure("nobody writes, and " + loud.joinToString { "${it.id} ${it.rounds.last()}" })
    }

    /** Until all three hold the same, and [so] of each. */
    private fun RoomPeers.agree(what: String, limit: Duration = this.limit, so: (RoomPeerProcess) -> Boolean) = all.forEach { peer ->
        peer.until("all to agree $what", limit, hopeless = { "it cannot read what another one writes".takeIf { peer.logged(UNREADABLE) > 0 } }) {
            all.all { so(it) && it.list == peer.list && it.map == peer.map }
        }
    }

    private val RoomPeerProcess.elements: List<String> get() = list.orEmpty().substringBefore(' ').split(',').filter { it.isNotEmpty() }

    /** How many elements its log holds, removed ones too. */
    private val RoomPeerProcess.kept: Int? get() = list?.substringAfter(' ')?.toInt()

    private companion object {
        /** A round compares two of the three. After so many every two have compared, in each direction. */
        const val ROUNDS = 20
        const val UNREADABLE = "unreadable state from"
        const val ANN_CANNOT_CLEAN_UP = "waited for all to agree that ann took it out of the log"

        /** A clean-up that works is done well within a second. This one never is. */
        val BROKEN_CLEAN_UP = 15.seconds
    }
}
