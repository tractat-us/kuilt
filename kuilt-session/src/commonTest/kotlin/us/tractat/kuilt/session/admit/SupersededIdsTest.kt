@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, us.tractat.kuilt.identity.IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.session.handAdmission

/** The host's bounded memory of superseded peer ids (#3159, Task 1.7, inherited obligation 3). */
class SupersededIdsTest {
    private val key = fakeDidKey(1)

    private fun notice(admission: Long, by: String) = HostNotice(handAdmission(admission), PeerId("old"), 1, HostMemberNotice.News.Superseded(by))

    @Test
    fun aSupersededIdIsAnsweredWithItsSuccessorForItsOwnKeyOnly() {
        val ids = SupersededIds(capacity = 4)
        ids.record(PeerId("old"), key, successor = PeerId("new"), notice(1, "new"))
        assertAll(
            { assertEquals(PeerId("new"), ids.successorFor(PeerId("old"), key)) },
            { assertNull(ids.successorFor(PeerId("old"), fakeDidKey(2)), "another key under that id is another device") },
            { assertNull(ids.successorFor(PeerId("new"), key), "the successor itself was never superseded") },
        )
    }

    @Test
    fun theRecordIsBoundedAndForgetsTheOldestFirst() {
        val ids = SupersededIds(capacity = 3)
        (1..5).forEach { ids.record(PeerId("old-$it"), key, successor = PeerId("new-$it"), notice(it.toLong(), "new-$it")) }
        assertAll(
            { assertEquals(3, ids.size, "never more than its capacity") },
            { assertNull(ids.successorFor(PeerId("old-1"), key)) },
            { assertNull(ids.successorFor(PeerId("old-2"), key)) },
            { assertEquals(PeerId("new-3"), ids.successorFor(PeerId("old-3"), key)) },
            { assertEquals(PeerId("new-5"), ids.successorFor(PeerId("old-5"), key)) },
        )
    }

    @Test
    fun anIdSeatedAgainIsForgotten() {
        val ids = SupersededIds(capacity = 3)
        ids.record(PeerId("old"), key, successor = PeerId("new"), notice(1, "new"))
        ids.forget(PeerId("old"))
        assertAll(
            { assertNull(ids.successorFor(PeerId("old"), key)) },
            { assertEquals(0, ids.size) },
        )
    }

    @Test
    fun aSuccessorSupersededInTurnPointsItsPredecessorsOnward() {
        // old → mid, then mid → new: a Hello from old is told the membership's current id.
        val ids = SupersededIds(capacity = 3)
        ids.record(PeerId("old"), key, successor = PeerId("mid"), notice(1, "mid"))
        ids.record(PeerId("mid"), key, successor = PeerId("new"), notice(1, "new"))
        assertEquals(PeerId("new"), ids.successorFor(PeerId("old"), key))
    }

    /** The takeover's own notice answers until the seat passes on again, and then one more is made, once. */
    @Test
    fun aNoticeIsMadeAgainOnlyWhenTheSeatHasPassedOn() {
        val ids = SupersededIds(capacity = 3)
        val first = notice(1, "mid")
        var made = 0
        fun answer() = ids.noticeFor(PeerId("old")) { old, by ->
            made++
            HostNotice(old.admission, old.peerId, old.number + 1, HostMemberNotice.News.Superseded(by.value))
        }
        ids.record(PeerId("old"), key, successor = PeerId("mid"), first)
        val untouched = answer()
        val madeBefore = made
        ids.record(PeerId("mid"), key, successor = PeerId("new"), notice(2, "new"))
        val onward = answer()
        val again = answer()
        assertAll(
            { assertSame(first, untouched, "the takeover's own notice") },
            { assertEquals(0, madeBefore, "which costs nothing more") },
            { assertEquals(HostMemberNotice.News.Superseded("new"), onward?.news, "then who has the seat now") },
            { assertEquals(2, onward?.number, "as a later notice") },
            { assertEquals(first.admission, onward?.admission, "about the same admission") },
            { assertSame(onward, again, "made once") },
            { assertEquals(1, made) },
            { assertNull(ids.noticeFor(PeerId("other")) { old, _ -> old }, "nothing for an id never superseded") },
        )
    }
}
