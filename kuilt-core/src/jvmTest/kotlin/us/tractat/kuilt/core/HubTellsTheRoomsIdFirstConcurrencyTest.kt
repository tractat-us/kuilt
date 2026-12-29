package us.tractat.kuilt.core

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a sender that sees the phone listed and sends at once needs a thread of its own.
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * The hub lists a phone in a room without waiting for the link to take the room's id. Whoever sends to the phone at that very moment still
 * comes after the id, also while both wait for room behind a large frame. On real threads.
 */
class HubTellsTheRoomsIdFirstConcurrencyTest {
    @Test
    fun aFrameSentAsSoonAsThePhoneIsListedComesAfterTheId() = runConcurrencyStress(cap = 1.minutes) { stage ->
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(source, scope, PeerId("server"), RoomAuthorizer.AllowAll, Dispatchers.Default, random = Random(0))
        val old = loom.host(Pattern("old"))
        val new = loom.host(Pattern("new"))
        for (room in listOf(old, new)) scope.launch { room.incoming.collect { } }
        repeat(ITERATIONS) { iter ->
            val id = PeerId("phone-$iter")
            val said = mutableListOf<String>()
            val (hubs, mine) = connectionPair()
            val link = HoldableConnection(hubs)
            source.offer(link)
            val phone = peerMesh(LinkMemory(id), listOf(mine), Dispatchers.Default, Random(iter))
            phone.broadcast(HubControl.encode(HubControl.Hello.THIS_BUILD))
            phone.say("old")
            stage.at("iter=$iter old") { "old=${old.peers.value} phone=${phone.peers.value} ${phone.state.value} parked=${link.parkedSends}" }
            old.peers.first { id in it }
            // On every other round the link takes frames all the time, and then nobody waits for long.
            if (iter % 2 == 0) link.hold()
            val large = scope.launch { old.sendTo(id, ByteArray(LARGE)) }
            val senders = List(3) {
                scope.launch {
                    new.peers.first { id in it }
                    if (it == 0) new.broadcast(byteArrayOf(1)) else new.sendTo(id, byteArrayOf(1))
                }
            }
            stage.at("iter=$iter new") { "old=${old.peers.value} new=${new.peers.value} phone=${phone.peers.value} ${phone.state.value} parked=${link.parkedSends}" }
            phone.say("new")
            new.peers.first { id in it }
            stage.at("iter=$iter read") { "said=$said old=${old.peers.value} new=${new.peers.value} phone=${phone.peers.value} ${phone.state.value} parked=${link.parkedSends} senders=$senders" }
            link.releaseAll()
            var ofNew = 0
            phone.incoming.first { frame ->
                val word = if (HubControl.isControl(frame)) HubControl.decode(frame) as? HubControl.RoomId else null
                if (word?.room == "new") said += "id"
                if (!HubControl.isControl(frame) && NamedFrame.decodeName(frame) == "new") {
                    said += "frame"
                    ofNew++
                }
                ofNew == senders.size
            }
            assertEquals(listOf("id", "frame", "frame", "frame"), said, "iter=$iter")
            (senders + large).joinAll()
            phone.close()
        }
        scope.coroutineContext.job.cancelAndJoin()
    }

    private suspend fun Seam.say(room: String) = broadcast(NamedFrame.encode(room.encodeToByteArray(), byteArrayOf(0)))

    private companion object {
        const val ITERATIONS = 400

        /** More than the hub holds for one link. */
        const val LARGE = 5 * 1024 * 1024
    }
}
