@file:OptIn(IdentityInternalApi::class, TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.HostRun
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.session.RoomLock
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/** When a host signs what it has to say, and what becomes of a signature that is too long in coming. */
class HostStatementsTest {
    private val ann = PeerId("ann")
    private val lock = RoomLock()
    private val budget = 10.seconds

    private fun TestScope.statements(scope: CoroutineScope = backgroundScope, signing: suspend () -> Unit): HostStatements {
        val scheme = FakeKeyScheme(Random(0)) { if (it is FakeKeyOperation.Sign) signing() }
        return HostStatements(scheme.key(1), "room", HostRun(ByteArray(HostRun.SIZE)), scope, lock, budget)
    }

    /**
     * A signer is the app's code, and may call the room back from another thread and wait for it. On an
     * unconfined scope a launch runs on the spot, so one made in the section would sign inside it.
     */
    @Test
    fun nothingIsSignedUnderTheRoomsLockEvenOnAnUnconfinedScope() = runTest {
        val signedUnderLock = mutableListOf<Boolean>()
        val statements = statements(backgroundScope + UnconfinedTestDispatcher(testScheduler)) { signedUnderLock += lock.isHeldByThisThread() }
        val signedInSection = mutableListOf<Int>()
        val (first, second) = lock.withLock {
            val first = statements.sign(statements.notice(statements.admit(), ann, News.Left))
            signedInSection += signedUnderLock.size
            val second = lock.withLock { statements.supersededAgain(first, by = PeerId("ann-2")) }
            signedInSection += signedUnderLock.size
            first to second
        }
        assertAll(
            { assertEquals(listOf(0, 0), signedInSection, "nothing is signed while the section runs") },
            { assertEquals(listOf(false, false), signedUnderLock, "both are signed at once after it, with the lock let go") },
        )
        assertNotNull(statements.wireOf(first))
        assertNotNull(statements.wireOf(second))
    }

    /**
     * The first lane reached the notice before the signer started, and the second after. The signature comes
     * between the ends of their waits. Then neither member may be told: one told alone would hold a roster
     * that the other does not.
     */
    @Test
    fun aSignatureTooLateForOneMemberIsSentToNone() = runTest {
        suspend fun heardWhenSigningTakes(seconds: Int): List<Boolean> {
            val statements = statements { delay(seconds.seconds) }
            val notice = statements.notice(statements.admit(), ann, News.Left)
            val early = async { statements.wireOf(notice) }
            delay(2.seconds)
            lock.withLock { statements.sign(notice) }
            delay(2.seconds)
            val late = async { statements.wireOf(notice) }
            return listOf(early, late).map { it.await() != null } + (statements.wireOf(notice) != null)
        }
        val inTime = heardWhenSigningTakes(seconds = 7)
        val tooLateForTheFirst = heardWhenSigningTakes(seconds = 9)
        assertAll(
            { assertEquals(listOf(true, true, true), inTime, "control: signed in time for both") },
            { assertEquals(listOf(false, false, false), tooLateForTheFirst, "signed at 11 s: the first gave up at 10 s, the second would at 14 s") },
        )
    }
}
