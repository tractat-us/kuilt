@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nearby

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the one link of a [NearbySeam] carries, whom it lets in, and when it is cut. */
class NearbySeamLinkTest {

    private val self = PeerId("self")
    private val remote = PeerId("remote")

    private suspend fun TestScope.woven(policy: DeliveryPolicy = DeliveryPolicy.Reliable): SeamRig =
        SeamRig(this, self, policy).also { it.meet(ENDPOINT, remote) }

    // ── what it carries ───────────────────────────────────────────────────────────────────────────

    /** Nearby takes 32 KiB at a time, and an app need not know. */
    @Test
    fun aMessageOfOneMegabyteCrossesEachWay() = nearbyTest {
        val rig = woven()
        val ours = Random(1).nextBytes(1024 * 1024)
        val theirs = Random(2).nextBytes(1024 * 1024)
        val here = async { rig.seam.incoming.first() }
        val there = async { rig.phone.mesh.incoming.first() }

        val sending = listOf(launch { rig.seam.broadcast(ours) }, launch { rig.phone.mesh.broadcast(theirs) })
        val heardHere = here.await().toByteArray()
        val heardThere = there.await().toByteArray()

        assertAll(
            { assertContentEquals(theirs, heardHere) },
            { assertContentEquals(ours, heardThere) },
            { assertTrue(rig.api.sent.size > 32, "rig: it went in pieces, ${rig.api.sent.size} of them") },
            { assertTrue(rig.api.sent.all { it.size <= MAX_PAYLOAD_BYTES }, "largest: ${rig.api.sent.maxOf { it.size }}") },
        )
        sending.forEach { it.join() }
        rig.seam.close()
    }

    /** An app may ask before anybody is there, and `null` would tell it that there is no limit. */
    @Test
    fun theBudgetIsTheSameBeforeAnybodyIsThereAsAfter() = nearbyTest {
        val rig = SeamRig(this, self)
        val alone = rig.seam.maxPayloadBytes

        rig.meet(ENDPOINT, remote)

        assertAll(
            { assertEquals(16 * 1024 * 1024 - 1, alone) },
            { assertEquals(alone, rig.seam.maxPayloadBytes) },
        )
        rig.seam.close()
    }

    /** The radio cannot wait for an app. So the far end has to, and what it had sent before is kept (#4657). */
    @Test
    fun anAppThatReadsSlowlyLosesNothing() = nearbyTest {
        val rig = woven(DeliveryPolicy(capacity = 1))
        val sent = List(500) { "$it".padEnd(2_000) }
        rig.phone.say(*sent.toTypedArray())
        advanceTimeBy(5.seconds)

        val read = async { rig.seam.incoming.take(sent.size).toList().map { it.toByteArray().decodeToString() } }

        assertEquals(sent, read.await())
        rig.seam.close()
    }

    // ── when it is cut ────────────────────────────────────────────────────────────────────────────

    /** A payload that the phone sends for a message of [bytes], and does not get to this end by itself. */
    private fun TestScope.payloadOf(rig: SeamRig, bytes: Int): ByteArray {
        rig.phone.isHeld = true
        val before = rig.phone.said.size
        backgroundScope.launch { rig.phone.mesh.broadcast(ByteArray(bytes)) }
        runCurrent()
        return rig.phone.said[before].also { assertEquals(MAX_PAYLOAD_BYTES, it.size, "rig: a full payload") }
    }

    /** Put [payload] on the radio again and again, with [between] after each. Returns how often, until the seam was over. */
    private fun SeamRig.flood(payload: ByteArray, between: () -> Unit): Int {
        repeat(1_000) { nth ->
            if (seam.state.value is SeamState.Torn) return nth
            api.payloads.tell(PayloadReceived(ENDPOINT, payload))
            between()
        }
        return 1_000
    }

    /** Whole messages that nobody has read cost at most the window of 256 KiB, the payload that breaks it, and what the app's own queue holds. */
    @Test
    fun aFarEndThatIgnoresItsWindowIsCut() = nearbyTest {
        val rig = woven(DeliveryPolicy(capacity = 1))
        val whole = payloadOf(rig, bytes = MAX_PAYLOAD_BYTES - 2)

        val taken = rig.flood(whole) { runCurrent() }

        assertAll(
            { assertIs<SeamState.Torn>(rig.seam.state.value) },
            { assertEquals(listOf(ENDPOINT), rig.api.disconnected, "and it is told by losing its link") },
            { assertTrue(taken in 8..11, "it sent $taken payloads of 32 KiB first") },
        )
    }

    /** One message that never ends costs the largest message there may be, 16 MiB. */
    @Test
    fun aMessageThatNeverEndsIsCutAtTheLargestThereMayBe() = nearbyTest {
        val rig = woven()
        val part = payloadOf(rig, bytes = 100_000)

        val taken = rig.flood(part) { runCurrent() }

        assertAll(
            { assertIs<SeamState.Torn>(rig.seam.state.value) },
            { assertTrue(taken in 512..514, "it sent $taken payloads of 32 KiB first") },
        )
    }

    /** Faster than this seam gets to run at all, the queue behind the radio's callback is what stops it, at 4 MiB. */
    @Test
    fun aFloodThatComesAllAtOnceEndsTheSession() = nearbyTest {
        val rig = woven()
        val whole = payloadOf(rig, bytes = MAX_PAYLOAD_BYTES - 2)

        rig.flood(whole) {}
        runCurrent()

        assertAll(
            { assertIs<SeamState.Torn>(rig.seam.state.value) },
            { assertEquals(listOf(ENDPOINT), rig.api.disconnected) },
        )
    }

    /** Bytes that are no part of the protocol used to leave a session that heard nothing more, and looked well (#1819). */
    @Test
    fun aPayloadThatMeansNothingEndsTheSession() = nearbyTest {
        val rig = woven()

        rig.api.payloads.tell(PayloadReceived(ENDPOINT, byteArrayOf(0, 0, 0, 7, 0, 5, 0, 6, 0xB)))
        runCurrent()

        assertAll(
            { assertIs<SeamState.Torn>(rig.seam.state.value) },
            { assertEquals(listOf(ENDPOINT), rig.api.disconnected) },
        )
    }

    /** A phone that takes nothing for 10 s is let go. Before, a send to it could wait for ever (#4526). */
    @Test
    fun aFarEndThatStopsReadingIsLetGo() = nearbyTest {
        val rig = woven()
        rig.phone.isDeaf = true
        rig.seam.broadcast(byteArrayOf(1))
        advanceTimeBy(9.seconds)
        val before = rig.seam.state.value

        advanceTimeBy(3.seconds)

        assertAll(
            { assertIs<SeamState.Woven>(before) },
            { assertIs<SeamState.Torn>(rig.seam.state.value) },
        )
    }

    // ── whom it lets in ───────────────────────────────────────────────────────────────────────────

    @Test
    fun anIdOutsideAsciiIsLetInUnchanged() = nearbyTest {
        val rig = SeamRig(this, self)
        rig.meet(ENDPOINT, PeerId("pêer-Ω-🧵"))
        assertEquals(setOf(self, PeerId("pêer-Ω-🧵")), rig.seam.peers.value)
        rig.seam.close()
    }

    /** It would be its own peer, and the end of the link would take it off its own roster (#1466). */
    @Test
    fun aFarEndWithThisPhonesOwnIdIsRefused() = assertRefused(self)

    @Test
    fun aFarEndWithABlankIdIsRefused() = assertRefused(PeerId(" "))

    private fun assertRefused(id: PeerId): TestResult = nearbyTest {
        val rig = SeamRig(this, self)

        assertFailsWith<ConnectionFailedException> { rig.meet(ENDPOINT, id) }
        runCurrent()

        assertAll(
            { assertEquals(setOf(self), rig.seam.peers.value) },
            { assertIs<SeamState.Weaving>(rig.seam.state.value, "the next one may still come") },
            { assertEquals(listOf(ENDPOINT), rig.api.disconnected) },
        )
        rig.seam.close()
    }

    /** Whoever gives up greets nobody any more, and hears of its own cancel and not of a link that failed. */
    @Test
    fun aGreetingThatIsCancelledEndsAsACancel() = nearbyTest {
        val rig = SeamRig(this, self)
        val link = rig.seam.connecting(ENDPOINT)
        var end: Throwable? = null
        val greeting = launch {
            try {
                rig.seam.open(link)
            } catch (thrown: Throwable) {
                end = thrown
                throw thrown
            }
        }
        runCurrent()
        assertTrue(greeting.isActive, "rig: it waits for the far end")

        greeting.cancelAndJoin()

        assertIs<CancellationException>(end)
        rig.seam.close()
    }

    /** 0.7 says its id first, and nothing around it. */
    @Test
    fun aFarEndWithAnOlderKuiltIsRefusedByName() = nearbyTest {
        val rig = SeamRig(this, self)
        val link = rig.seam.connecting(ENDPOINT)
        rig.api.payloads.tell(PayloadReceived(ENDPOINT, "6f1c2a7e-phone".encodeToByteArray()))

        val failure = assertFailsWith<ConnectionFailedException> { rig.seam.open(link) }

        assertAll(
            { assertTrue("Hello" in failure.message.orEmpty(), failure.message) },
            { assertEquals(listOf(ENDPOINT), rig.api.disconnected) },
        )
        rig.seam.close()
    }

    private companion object {
        const val ENDPOINT = "ep-remote"
    }
}
