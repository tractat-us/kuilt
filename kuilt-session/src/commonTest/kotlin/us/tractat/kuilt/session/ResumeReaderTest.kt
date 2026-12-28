@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.FlakyLifecycleSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import us.tractat.kuilt.session.admit.ProtocolVersion

/**
 * A joiner's room loses no frame when its link heals in place and it says Hello again (#4334).
 *
 * Such a link keeps one [Seam.incoming] across the drop, so a room that cancels its reader there and
 * starts another loses whatever the first was holding: a frame handed to it that it never ran for, or
 * one it was part way through delivering. Each schedule is forced here in virtual time. The host is
 * played by hand over a [FakeSeam].
 */
class ResumeReaderTest {

    @Test
    fun `a frame that lands as the room resumes is delivered`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = rig()
        val heard = mutableListOf<String>()
        backgroundScope.launch { rig.room.incoming.collect { heard += it.payload.decodeToString() } }
        rig.fromHost("one")
        // The room's own coroutine runs this between the heal and the restart of its reader. The reader is
        // parked on the seam, so it is handed the frame, and has not run when the room moves on.
        rig.onReweave = { rig.fake.deliver(HOST, "two".encodeToByteArray()) }

        rig.dropAndHeal()
        rig.fromHost("three")

        assertAll(
            { assertEquals(listOf("one", "two", "three"), heard, "what the host said, in order") },
            { assertEquals(1, rig.reHellos(), "rig: the room resumed") },
        )
        rig.room.leave()
    }

    @Test
    fun `a frame the reader is still delivering as the room resumes is delivered`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = rig()
        val view = rig.room.channel(CHANNEL)
        val caughtUp = CompletableDeferred<Unit>()
        val heard = mutableListOf<Int>()
        backgroundScope.launch {
            view.incoming.collect {
                caughtUp.await()
                heard += it.decodeToString().toInt()
            }
        }
        runCurrent()
        // One more than the stuck subscriber and the buffer in front of it hold between them, and then
        // some, so the room's reader is stopped half way through handing one over.
        repeat(MORE_THAN_BUFFERED) { n ->
            rig.fake.deliver(HOST, RoomChannel.frame(RoomChannel.channelSubId(CHANNEL), "$n".encodeToByteArray()))
            runCurrent()
        }
        val takenBeforeDrop = rig.taken

        rig.dropAndHeal()
        caughtUp.complete(Unit)
        runCurrent()

        assertAll(
            { assertEquals(emptyList(), List(MORE_THAN_BUFFERED) { it } - heard.toSet(), "channel frames lost") },
            { assertEquals(heard.sorted().distinct(), heard, "channel frames came once and in order") },
            { assertTrue(takenBeforeDrop < MORE_THAN_BUFFERED, "rig: the reader was stopped mid-delivery (took $takenBeforeDrop)") },
            { assertEquals(1, rig.reHellos(), "rig: the room resumed") },
        )
        rig.room.leave()
    }

    @Test
    fun `a link that heals in place is read once for its whole life`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = rig()

        repeat(3) { rig.dropAndHeal() }

        assertAll(
            { assertEquals(1, rig.readings, "readings of the link's incoming") },
            { assertTrue(rig.reHellos() >= 1, "rig: the room resumed") },
        )
        rig.room.leave()
    }

    /** A joiner's room on a link that heals in place, admitted by a host this class plays. */
    private class Rig(private val test: TestScope, val fake: FakeSeam) {
        private val link = FlakyLifecycleSeam(fake, test.backgroundScope)

        /** How many times anyone has collected the link's `incoming`, and how many frames they took of it. */
        var readings = 0
            private set
        var taken = 0
            private set

        val seam: Seam = object : Seam by link {
            override val incoming: Flow<Swatch> = flow {
                readings++
                link.incoming.collect {
                    taken++
                    emit(it)
                }
            }
        }

        /** Run once, at the next re-weave, when the link is whole again. */
        var onReweave: suspend () -> Unit = {}
        lateinit var room: SeamRoom

        /** The link heals in place here, and drops nothing from then on: it drops what it is given while weaving. */
        suspend fun reweave(): Seam {
            link.recover()
            val hook = onReweave
            onReweave = {}
            hook()
            return seam
        }

        fun reHellos(): Int = fake.directed.count { AdmitMessage.decode(it.second) is AdmitMessage.Hello }

        suspend fun fromHost(text: String) = fromHost(text.encodeToByteArray())

        suspend fun fromHost(payload: ByteArray) {
            fake.deliver(HOST, payload)
            test.runCurrent()
        }

        /** The host leaves the link, and the room resumes on it. */
        fun dropAndHeal() {
            link.enterWeaving()
            test.runCurrent()
        }
    }

    private suspend fun TestScope.rig(): Rig {
        val rig = Rig(this, FakeSeam(selfId = JOINER, initialPeers = setOf(JOINER, HOST)))
        rig.room = SeamRoomFactory(
            loom = InMemoryLoom(),
            scope = backgroundScope,
            clock = virtualClock(),
            deviceKeyStore = fakeKeyStore(1),
            actAs = { ActAs.Device },
            deviceId = { "device-1" },
            heartbeatConfig = HeartbeatConfig(interval = 100.milliseconds, timeout = 1.seconds, reconnectWindow = 4.seconds),
            admitTimeout = 1.seconds,
        ).adopt(rig.seam, AdoptRole.Joiner, memberName = "Joiner", reweave = { rig.reweave() }) as SeamRoom
        runCurrent()
        val hello = rig.fake.broadcasts.mapNotNull { AdmitMessage.decode(it) as? AdmitMessage.Hello }.single()
        val nonce = ByteArray(Challenge.NONCE_SIZE) { 3 }
        val challenge = Challenge.signV3(
            fakeDeviceKey(0), null, ROOM, null, ProtocolVersion.SUPPORTED, ProtocolVersion.SUPPORTED, HOST.value, JOINER.value, assertNotNull(hello.joinerNonce), nonce,
        )
        rig.fromHost(AdmitMessage.encode(AdmitMessage.Challenge(challenge.wire)))
        rig.fromHost(
            AdmitMessage.encode(
                AdmitMessage.Welcome(
                    JOINER.value, "Joiner", "s", fakeDidKey(1), roomId = ROOM, answers = hello.joinerNonce,
                ).signedBy(fakeDeviceKey(0), ROOM, nonce),
            ),
        )
        rig.fromHost(AdmitMessage.encode(AdmitMessage.Welcome(HOST.value, "Host", HOST.value, fakeDeviceKey(0).id)))
        assertTrue(rig.room.roster.value.any { it.id == HOST }, "rig: the joiner was admitted")
        advanceTimeBy(200.milliseconds) // the host's detector has seen it present, so its leaving is a tear
        runCurrent()
        return rig
    }

    private companion object {
        val HOST = PeerId("host")
        val JOINER = PeerId("joiner")
        const val ROOM = "room-1"
        const val CHANNEL = "moves"
        const val MORE_THAN_BUFFERED = 300
    }
}
