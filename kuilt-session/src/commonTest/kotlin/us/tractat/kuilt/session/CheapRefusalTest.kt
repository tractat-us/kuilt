@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A member checks no signature on a frame it would refuse whoever signed it (#4425).
 *
 * Anybody who can write the host's peer id can send such frames as fast as the link takes them, and the host
 * itself repeats every entry when a member reconnects. A check costs far more than reading the frame.
 */
class CheapRefusalTest {
    private val ann = PeerId("ann")
    private val bob = PeerId("bob")

    @Test
    fun whatWouldBeRefusedAnywayCostsNoSignatureCheck() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        var checks = 0
        val counting = FakeKeyScheme(Random(2)) { if (it is FakeKeyOperation.Verify) checks++ }
        val board = Switchboard(setOf(KEY_SEAT_HOST, ann, bob))
        boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        boardRoom(board, ann, fakeKeyStore(1), SessionRole.Joiner)
        val bobRoom = boardRoom(board, bob, fakeKeyStore(2, counting), SessionRole.Joiner)
        runCurrent()
        val entry = board.delivered(KEY_SEAT_HOST, bob).welcomesFor(ann).last()
        val about = assertNotNull(HostRosterEntryV2.decode(assertNotNull(entry.rosterEntry)), "rig: Ann's entry decodes").admission
        val hostKey = fakeKeyStore(HOST_DEVICE).deviceKey()

        suspend fun checksFor(message: AdmitMessage): Int {
            val before = checks
            board.inject(KEY_SEAT_HOST, bob, message)
            runCurrent()
            return checks - before
        }

        suspend fun notice(number: Int, signer: DeviceKey = hostKey, roomId: String = KEY_SEAT_ROOM.value, admission: AdmissionId = about, news: News = News.Unpaused) =
            AdmitMessage.Notice(HostMemberNotice.sign(signer, roomId, admission, ann.value, number, news).wire)

        val refused = mapOf(
            "the entry of somebody who is here" to checksFor(entry),
            "another host's key" to checksFor(notice(1, signer = fakeDeviceKey(66))),
            "another room" to checksFor(notice(1, roomId = "elsewhere")),
            "another run" to checksFor(notice(1, admission = AdmissionId(TEST_RUN, about.number))),
        )
        val first = checksFor(notice(1, news = News.Paused(99_000)))
        val shownAway = bobRoom.roster.value.single { it.id == ann }.liveness
        val again = checksFor(notice(1, news = News.Paused(99_000)))
        val forged = checksFor(notice(2, signer = Impostor(hostKey.id, fakeDeviceKey(66))))

        assertAll(
            { assertEquals(refused.mapValues { 0 }, refused) },
            { assertEquals(0, again, "a notice taken already") },
            { assertEquals(1, first, "control: one that may be true is checked, once") },
            { assertTrue(shownAway is Liveness.Partitioned, "control: and acted on") },
            { assertEquals(1, forged, "the limit: a forgery that names the right key and a new number has to be checked") },
        )
    }
}
