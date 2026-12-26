package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread stress of the handshake against redials, restarts, cancels and closes.
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** Links that come up, go, and come up again under one id while frames flow, on real threads (#4518). */
class CompositeHandshakeConcurrencyTest {
    /**
     * One ply is steady, and the other is detached and redialled under the same transport id all the time. Whatever that
     * does, the steady one carries every frame, so every frame is heard, once and in order, at both ends.
     *
     * The senders keep the steady ply less than [PlyLinkTable.MAX_HELD] frames behind. Past that the receiver may give up
     * what it would still have brought.
     */
    @Test
    fun aLinkThatComesAndGoesTakesNothingFromASteadyOne() = runConcurrencyStress { stage ->
        repeat(150) { iter ->
            val fabrics = plies()
            val phonePlies = MutableStateFlow(fabrics)
            stage.at("iter=$iter meet")
            val host = CompositeLoom(fabrics, Dispatchers.Default).host(Pattern("host"))
            val phone = CompositeLoom(phonePlies, Dispatchers.Default).weave(Rendezvous.Existing(InMemoryTag("phone"), PHONE))
            awaitLinks(host, 2)
            awaitLinks(phone, 2)
            coroutineScope {
                val redials = launch(Dispatchers.Default) {
                    while (isActive) {
                        phonePlies.value = fabrics.take(1)
                        repeat(Random.nextInt(20)) { yield() }
                        phonePlies.value = fabrics
                        repeat(Random.nextInt(60)) { yield() }
                    }
                }
                val counts = listOf(AtomicInteger(), AtomicInteger())
                val heard = listOf(host, phone).zip(counts) { end, count -> async(Dispatchers.Default) { end.hears(until = LAST, count) } }
                stage.at("iter=$iter send")
                for ((from, to, heardThere) in listOf(Triple(host, phone, counts[1]), Triple(phone, host, counts[0]))) {
                    launch(Dispatchers.Default) {
                        repeat(FRAMES) { n ->
                            while (n - heardThere.get() >= PlyLinkTable.MAX_HELD - 1) yield()
                            if (n % 3 == 0) from.sendTo(to.selfId, number(n)) else from.broadcast(number(n))
                        }
                        from.broadcast(number(LAST))
                    }
                }
                stage.at("iter=$iter hear") { "heard $counts\n" + linksOf("host" to host, "phone" to phone) }
                val everything = (0 until FRAMES).toList() + LAST
                val (atHost, atPhone) = heard.map { it.await() }
                redials.cancel()
                assertAll({ assertEquals(everything, atHost, "iter=$iter host") }, { assertEquals(everything, atPhone, "iter=$iter phone") })
            }
            phonePlies.value = fabrics
            stage.at("iter=$iter both links come up again") { linksOf("host" to host, "phone" to phone) }
            awaitLinks(host, 2)
            awaitLinks(phone, 2)
            host.close()
            phone.close()
        }
    }

    /**
     * A device leaves and comes back under its old id again and again, while callers are cancelled in the middle of their
     * sends. Each life of it hears frames once and in order, and the last one is reached. Somebody who stays hears every
     * frame that was not taken back.
     */
    @Test
    fun aDeviceThatRestartsUnderItsIdIsAlwaysReachedAgain() = runConcurrencyStress { stage ->
        repeat(150) { iter ->
            val fabrics = plies()
            stage.at("iter=$iter meet")
            val host = CompositeLoom(fabrics, Dispatchers.Default).host(Pattern("host"))
            val ann = CompositeLoom(fabrics, Dispatchers.Default).join(InMemoryTag("ann"))
            awaitLinks(host, 2)
            awaitLinks(ann, 2)
            coroutineScope {
                val atAnn = async(Dispatchers.Default) { ann.hears(until = LAST) }
                val kept = ConcurrentLinkedQueue<Int>()
                val sending = launch(Dispatchers.Default) {
                    var n = 0
                    while (isActive) {
                        val frame = ++n
                        val call = launch { host.broadcast(number(frame)) }
                        if (frame % 5 == 0) call.cancel()
                        call.join()
                        if (!call.isCancelled) kept += frame
                    }
                }
                val lives = List(4) { life ->
                    val phone = CompositeLoom(fabrics, Dispatchers.Default).weave(Rendezvous.Existing(InMemoryTag("phone"), PHONE))
                    val heard = ConcurrentLinkedQueue<Int>()
                    val reading = launch(Dispatchers.Default) { phone.incoming.collect { heard += number(it.toByteArray()) } }
                    stage.at("iter=$iter life $life") { "the phone heard $heard\n" + linksOf("host" to host, "phone" to phone, "Ann" to ann) }
                    phone.peers.first { host.selfId in it }
                    while (heard.size < 5) yield()
                    if (life < 3) phone.close()
                    reading.takeIf { life < 3 }?.join()
                    Triple(phone, heard, reading)
                }
                stage.at("iter=$iter stop")
                sending.cancel()
                sending.join()
                val (phone, heard, reading) = lives.last()
                stage.at("iter=$iter last") { "the phone heard $heard\n" + linksOf("host" to host, "phone" to phone, "Ann" to ann) }
                awaitLinks(host, 4)
                host.sendTo(PHONE, number(LAST))
                host.sendTo(ann.selfId, number(LAST))
                while (LAST !in heard) yield()
                reading.cancel()
                val annHeard = atAnn.await()
                assertAll(
                    { assertEquals(emptySet(), kept.toSet() - annHeard.toSet(), "iter=$iter ann heard what was sent") },
                    { assertEquals(annHeard.sorted().distinct(), annHeard, "iter=$iter ann, once and in order") },
                    {
                        for ((_, all) in lives) assertEquals(all.sorted().distinct(), all.toList(), "iter=$iter a life of the phone, once and in order")
                    },
                )
                phone.close()
            }
            host.close()
            ann.close()
        }
    }

    /** Every end closes in the middle of handshakes and sends. Nothing hangs, and nothing but the closing is thrown. */
    @Test
    fun closingInTheMiddleOfAHandshakeLetsEverybodyGo() = runConcurrencyStress { stage ->
        repeat(300) { iter ->
            val fabrics = plies()
            stage.at("iter=$iter")
            coroutineScope {
                val host = CompositeLoom(fabrics, Dispatchers.Default).host(Pattern("host"))
                val phone = CompositeLoom(fabrics, Dispatchers.Default).weave(Rendezvous.Existing(InMemoryTag("phone"), PHONE))
                for (seam in listOf(host, phone)) {
                    launch(Dispatchers.Default) { seam.sendUntilClosed() }
                    launch(Dispatchers.Default) {
                        repeat(Random.nextInt(200)) { yield() }
                        seam.close()
                    }
                }
            }
        }
    }

    private suspend fun Seam.sendUntilClosed() {
        try {
            while (true) broadcast(number(1))
        } catch (closed: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            if (closed is CancellationException) throw AssertionError("a close was taken for a cancellation", closed)
        }
    }

    private fun plies() = List(2) { PlyId("ply-$it") to (InMemoryLoom() as Loom) }

    private suspend fun awaitLinks(seam: Seam, count: Int) {
        while ((seam as CompositeSeam).peersStrandOrNull()?.idMap?.size != count) yield()
    }

    private suspend fun Seam.hears(until: Int, count: AtomicInteger = AtomicInteger()): List<Int> {
        val heard = mutableListOf<Int>()
        incoming.first {
            heard += number(it.toByteArray())
            count.incrementAndGet()
            heard.last() == until
        }
        return heard
    }

    private fun number(n: Int) = byteArrayOf((n shr 16).toByte(), (n shr 8).toByte(), n.toByte())

    private fun number(b: ByteArray) = b.fold(0) { n, byte -> (n shl 8) or byte.toUByte().toInt() }

    private companion object {
        val PHONE = PeerId("phone")
        const val FRAMES = 200
        const val LAST = 0xFFFFFF
    }
}
