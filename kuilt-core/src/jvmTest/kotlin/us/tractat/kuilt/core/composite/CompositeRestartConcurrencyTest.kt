package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread stress of a device that restarts unseen while its peer sends.
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import us.tractat.kuilt.test.testCapability
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * A phone restarts under one id and one transport id, and the host's plies never say so. The host also sends to Ann, so its
 * counts for the phone's two runs differ (#4518).
 */
class CompositeRestartConcurrencyTest {
    @Test
    fun aPhoneThatRestartsUnseenHearsNoFrameTwice() = runConcurrencyStress { stage ->
        repeat(ITERATIONS) { iter ->
            coroutineScope {
                val wires = List(2) { Wire("wire-$it", this) }
                val room = InMemoryLoom()
                stage.at("iter=$iter meet")
                val host = CompositeLoom(wires.map { it.id to it.loom(HOST) } + (ROOM to room), Dispatchers.Default).host(Pattern("host"))
                val ann = CompositeLoom(listOf(ROOM to room), Dispatchers.Default).join(InMemoryTag("ann"))
                val sent = AtomicInteger()
                val heardByAnn = AtomicInteger()
                // Unread, her inbox fills after 256 frames. Then a call to her waits for good, and nothing more is sent to anyone.
                val annReads = launch(Dispatchers.Default) { ann.incoming.collect { heardByAnn.incrementAndGet() } }
                val sending = launch(Dispatchers.Default) {
                    while (isActive) {
                        host.broadcast(number(sent.incrementAndGet()))
                        host.trySendTo(ann.selfId, number(sent.incrementAndGet()))
                        repeat(Random.nextInt(4)) { yield() }
                    }
                }
                val lives = List(LIVES) { life ->
                    val phone = CompositeLoom(wires.map { it.id to it.loom(PHONE) }, Dispatchers.Default)
                        .weave(Rendezvous.Existing(InMemoryTag("phone"), PeerId("phone")))
                    val heard = ConcurrentLinkedQueue<Int>()
                    val reading = launch(Dispatchers.Default) { phone.incoming.collect { heard += number(it.toByteArray()) } }
                    stage.at("iter=$iter life $life") {
                        "sent $sent, Ann heard $heardByAnn, the phone heard $heard\n" + linksOf("host" to host, "phone" to phone, "Ann" to ann)
                    }
                    val enough = if (life == LIVES - 1) 5 else Random.nextInt(3)
                    while (heard.size < enough) yield()
                    phone.close()
                    reading.join()
                    heard.toList()
                }
                sending.cancelAndJoin()
                host.close()
                ann.close()
                annReads.join()
                wires.forEach { it.cut() }
                assertAll(
                    { assertEquals(lives.map { it.distinct() }, lives, "iter=$iter heard twice") },
                    { assertEquals(lives.map { it.sorted() }, lives, "iter=$iter out of order") },
                )
            }
        }
    }

    private suspend fun Seam.trySendTo(peer: PeerId, payload: ByteArray) {
        if (peer in peers.value) sendTo(peer, payload)
    }

    /**
     * One path between two devices. Each end lists the other all the time, whoever is there. What goes to the host takes a
     * while, so it may answer a phone that has restarted since.
     */
    private class Wire(name: String, scope: CoroutineScope) {
        val id = PlyId(name)

        /** Closed until somebody is there. An open one that nobody reads would fill, and keep a writer waiting for good. */
        private val inboxes = List(2) { MutableStateFlow(Channel<Swatch>().also { it.close() }) }
        private val toHost = Channel<Swatch>(ROOM_ENOUGH)
        private val carrying = scope.launch(Dispatchers.Default) {
            for (swatch in toHost) {
                repeat(Random.nextInt(200)) { yield() }
                inboxes[HOST].value.sendOrLose(swatch)
            }
        }

        fun cut() = carrying.cancel()

        fun loom(side: Int): Loom = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = End(side)
        }

        /** Nobody is told that what was sent to a phone that has gone is lost. */
        private suspend fun Channel<Swatch>.sendOrLose(swatch: Swatch) {
            try {
                send(swatch)
            } catch (_: ClosedSendChannelException) {
            }
        }

        private fun radio(side: Int) = PeerId("${id.value}-$side")

        private inner class End(private val side: Int) : Seam {
            private val inbox = Channel<Swatch>(ROOM_ENOUGH).also { inboxes[side].value = it }
            override val selfId = radio(side)
            override val peers: StateFlow<Roster> = MutableStateFlow(Roster(selfId, setOf(radio(HOST), radio(PHONE))))
            override val state = MutableStateFlow<SeamState>(SeamState.Woven)
            override val capability = MutableStateFlow(testCapability(emptySet(), FabricAvailability.Available))
            override val incoming: Flow<Swatch> = inbox.receiveAsFlow()

            override suspend fun broadcast(payload: ByteArray) = error("a composite sends by sendTo")

            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                check(state.value is SeamState.Woven) { "torn" }
                val swatch = Swatch(payload, sender = selfId)
                if (side == PHONE) toHost.send(swatch) else inboxes[PHONE].value.sendOrLose(swatch)
            }

            override suspend fun close(reason: CloseReason) {
                state.value = SeamState.Torn(reason)
                inbox.close()
                // That alone would leave a sender who waits for room there waiting for good.
                while (inbox.tryReceive().isSuccess) Unit
            }

            override fun arrivedFrom(peer: PeerId): Long? = null
            override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
        }
    }

    private fun number(n: Int) = byteArrayOf((n shr 16).toByte(), (n shr 8).toByte(), n.toByte())

    private fun number(b: ByteArray) = b.fold(0) { n, byte -> (n shl 8) or byte.toUByte().toInt() }

    private companion object {
        const val HOST = 0
        const val PHONE = 1
        const val LIVES = 4
        const val ITERATIONS = 300
        const val ROOM_ENOUGH = 1024
        val ROOM = PlyId("room")
    }
}
