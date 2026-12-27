@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Always
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.core.fabric.meshNonce
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A [MuxServerLoom] gives each link a mesh of its own, so no two links are ranked against each other. The same phone
 * against one shared mesh is kept out: `MeshLinkGreetingTest.aNewMemoryForEachDialIsKeptOutUntilTheHubMovesOn`.
 */
class HubWritesToTheLinkLastHeardTest {
    private val phone = PeerId("phone")

    /** The dead link would win every ranking: it counted three drops and has the least nonce. The new ones forget. */
    @Test
    fun aPhoneThatForgetsIsBackAtItsFirstDial(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(source, backgroundScope, PeerId("server"), RoomAuthorizer.AllowAll, dispatcher, random = Random(0))
        val room = loom.host(Pattern("table"))
        val atTheHub = mutableListOf<String>()
        backgroundScope.launch { room.incoming.collect { atTheHub += it.decodeToString() } }

        suspend fun dial(memory: LinkMemory, nonce: Byte, says: String): Pair<Seam, List<String>> {
            val (hubs, mine) = connectionPair()
            source.offer(hubs)
            val channel = NamedMux(peerMesh(memory, listOf(mine), dispatcher, Always(meshNonce(nonce))), backgroundScope).channel("table")
            val heard = mutableListOf<String>()
            backgroundScope.launch { channel.incoming.collect { heard += it.decodeToString() } }
            channel.broadcast(says.encodeToByteArray())
            runCurrent()
            return channel to heard
        }

        val (old, toOld) = dial(LinkMemory(phone).also { memory -> repeat(3) { memory.dropped() } }, nonce = 0, says = "first")
        val answered = (1..3).map { n ->
            val (_, heard) = dial(LinkMemory(phone), nonce = 0x7f, says = "again $n")
            room.sendTo(phone, "hello $n".encodeToByteArray())
            runCurrent()
            heard.toList()
        }
        val quiet = toOld.toList()
        // It was only asleep, and speaks again.
        old.broadcast("awake".encodeToByteArray())
        runCurrent()
        room.sendTo(phone, "you again".encodeToByteArray())
        runCurrent()
        val declared = loom.capability().features to room.capability.value.features
        assertAll(
            { assertEquals(listOf("first", "again 1", "again 2", "again 3", "awake"), atTheHub, "each dial is heard") },
            { assertEquals(listOf(listOf("hello 1"), listOf("hello 2"), listOf("hello 3")), answered, "and answered") },
            { assertEquals(emptyList(), quiet, "the old link, which says nothing, is written to no more") },
            { assertEquals(listOf("you again"), toOld, "until it does") },
            { assertIs<FeatureSupport.None>(declared.first[Replaceable], "so it claims no choice between links") },
            { assertEquals(declared.first, declared.second, "nor does its room") },
            { assertEquals(FeatureSupport.Shared, declared.first[Paced]) },
        )
    }
}
