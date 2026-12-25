@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, us.tractat.kuilt.identity.IdentityInternalApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.identity.HostMemberNotice.News

/**
 * A never-admitted joiner is never told its seat is another's: it has none. A superseded refusal of its
 * first Hello, whoever signed the notice, is a refusal like any other, and ends the join once, with the
 * code (#4425): [MembershipEvent.AdmissionFailed], never `Left(self, Superseded)`, which would tell the app
 * that a seat it never had was taken. That holds with another refusal queued ahead of it, and alone.
 *
 * The real host sends one to a new process that reuses a superseded peer id.
 */
class SupersededEndsOnceTest {
    private val self = PeerId("tab-a")
    private val host = PeerId("host")

    @Test
    fun aSupersededRefusalOfAFirstHelloFailsTheJoinOnce() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val alone = terminalAfter { nonce -> listOf(superseded(nonce)) }
        val queued = terminalAfter { nonce -> listOf(AdmitMessage.Reject("key-conflict: held", RejectCode.KeyConflict, nonce), superseded(nonce)) }
        assertAll(
            { assertEquals(listOf(RejectCode.Superseded), alone, "alone: the join failed, once, as superseded") },
            { assertEquals(listOf(RejectCode.KeyConflict), queued, "queued behind another refusal: once, as the first said") },
        )
    }

    private suspend fun superseded(nonce: ByteArray): AdmitMessage.Reject =
        AdmitMessage.Reject.superseded(handNotice(TEST_DEVICE_B, "room-1", self, News.Superseded("tab-b"), admission = 1).statement, nonce)

    /** The code each [MembershipEvent.AdmissionFailed] gives when a joiner's first Hello is answered with [rejects]; `null` for any other ending. */
    private suspend fun TestScope.terminalAfter(rejects: suspend (nonce: ByteArray) -> List<AdmitMessage.Reject>): List<RejectCode?> {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, host))
        val room = SeamRoomFactory(
            InMemoryLoom(),
            backgroundScope,
            virtualClock(),
            fakeKeyStore(1),
            actAs = { ActAs.Device },
            deviceId = { "device-1" },
            heartbeatConfig = KEY_SEAT_HEARTBEAT,
            admitTimeout = KEY_SEAT_ADMIT_TIMEOUT,
        ).adopt(seam, AdoptRole.Joiner, memberName = "A") as SeamRoom
        val log = EventLog(room, backgroundScope)
        testScheduler.runCurrent()
        val hello = seam.broadcasts.mapNotNull { AdmitMessage.decode(it) as? AdmitMessage.Hello }.single()
        val nonce = checkNotNull(hello.joinerNonce) { "a current Hello carries a nonce" }
        val checks = mutableListOf<Boolean>()
        room.rejectCheckedForTest = { answersLatest -> checks += answersLatest }

        val answers = rejects(nonce)
        answers.forEach { seam.deliver(host, AdmitMessage.encode(it)) }
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(KEY_SEAT_ADMIT_TIMEOUT * 2)
        testScheduler.runCurrent()
        assertEquals(answers.map { true }, checks, "rig: every Reject named the latest Hello")
        return log.since(0)
            .filter { it is MembershipEvent.AdmissionFailed || (it is MembershipEvent.Left && it.peerId == self) }
            .map { ((it as? MembershipEvent.AdmissionFailed)?.reason as? AdmissionFailure.Rejected)?.code }
    }
}
