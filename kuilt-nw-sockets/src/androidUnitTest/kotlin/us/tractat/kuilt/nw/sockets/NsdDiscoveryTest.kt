@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // virtual time

package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** What Android's callbacks come to, over a [FakeNsd] and virtual time. `NsdDeviceTest` has the real ones. */
class NsdDiscoveryTest {
    private val us = Advertisement(SERVICE_TYPE, name = "phone", port = 4242, peerId = "phone")
    private val tablet = service("tablet")

    private class Collected<T>(val job: Job, private val got: List<T>) : List<T> by got

    /** Collects in the background, and gives what has arrived so far. */
    private fun <T> TestScope.collecting(flow: Flow<T>): Collected<T> {
        val got = mutableListOf<T>()
        return Collected(backgroundScope.launch { flow.toList(got) }, got).also { settle() }
    }

    private fun TestScope.settle(time: Duration = 1.seconds) {
        advanceTimeBy(time)
        runCurrent()
    }

    private fun found(peer: FoundPeer) = PeerSighting.Found(peer)
    private fun lost(name: String) = PeerSighting.Lost(name)

    @Test
    fun stoppingEndsOnlyOnceTheNameIsFreeAgain() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val discovery = NsdDiscovery(nsd)
        val names = List(3) {
            val advertising = collecting(discovery.advertise(us))
            advertising.job.cancelAndJoin()
            advertising.toList()
        }
        assertEquals(List(3) { listOf("phone") }, names)
    }

    @Test
    fun anAdvertisementStoppedBeforeItWasAcceptedIsWithdrawnToo() = runTest {
        val nsd = FakeNsd(backgroundScope).apply { answerTime = 3.seconds }
        val advertising = collecting(NsdDiscovery(nsd).advertise(us)) // a second has gone by, and nothing is accepted
        advertising.job.cancelAndJoin() // waits past the acceptance, for the withdrawal
        nsd.answerTime = 1.seconds
        assertAll(
            { assertEquals(emptyList(), advertising.toList()) },
            { assertEquals(4.seconds.inWholeMilliseconds, currentTime) },
        )
        assertEquals("phone", NsdDiscovery(nsd).advertise(us).first())
    }

    @Test
    fun aWithdrawalNobodyAnswersIsNotWaitedForForEver() = runTest {
        val nsd = FakeNsd(backgroundScope).apply { isSilentAboutWithdrawals = true }
        val advertising = collecting(NsdDiscovery(nsd).advertise(us))
        val before = currentTime
        advertising.job.cancelAndJoin()
        assertEquals(WITHDRAWAL_LIMIT.inWholeMilliseconds, currentTime - before)
    }

    @Test
    fun theNameIsTheOneAndroidMadeOfItAndIsReportedAgainOnlyWhenItChanges() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val discovery = NsdDiscovery(nsd)
        collecting(discovery.advertise(us))
        val names = collecting(discovery.advertise(us))
        nsd.publishings.last().run {
            rename("phone (2)")
            rename("phone (3)")
        }
        settle()
        assertEquals(listOf("phone (2)", "phone (3)"), names.toList())
    }

    @Test
    fun anAdvertisementThatFailsLateFails() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val advertising = async(start = CoroutineStart.UNDISPATCHED) { runCatchingFailure { NsdDiscovery(nsd).advertise(us).toList() } }
        settle()
        assertTrue(advertising.isActive)
        val before = currentTime
        nsd.publishings.single().fail()
        advertising.await()
        assertEquals(before, currentTime, "it waited for a withdrawal that is not coming")
    }

    @Test
    fun anAdvertisementThatIsRefusedFails() = runTest {
        val nsd = FakeNsd(backgroundScope).apply { refusal = SecurityException("no") }
        runCatchingFailure { NsdDiscovery(nsd).advertise(us).toList() }
    }

    private suspend fun runCatchingFailure(block: suspend () -> Unit): NsdFailure = assertFailsWith<NsdFailure> { block() }

    @Test
    fun aPeerIsListedOnceItIsKnownAndAgainWhenItMovesOrReturns() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val seen = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        nsd.searches.single().finds(tablet)
        settle()
        assertEquals(emptyList(), seen.toList())
        val story = listOf(peer("tablet"), peer("tablet"), peer("tablet", port = 7001), null, peer("tablet", port = 7001))
        story.forEach {
            nsd.tell(tablet, it)
            settle()
        }
        assertEquals(listOf(found(peer("tablet")), found(peer("tablet", port = 7001)), lost("tablet"), found(peer("tablet", port = 7001))), seen.toList())
    }

    @Test
    fun aPeerHeardOnTwoNetworksIsLostOnlyWithTheLast() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val seen = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        val (wifi, cable) = listOf(service("tablet", network = 1), service("tablet", network = 2))
        nsd.searches.single().run {
            finds(wifi)
            finds(cable)
            settle()
            nsd.tell(wifi, peer("tablet"))
            nsd.tell(cable, peer("tablet", address = "10.0.0.30"))
            settle()
            loses(wifi)
            settle()
            loses(cable)
            settle()
        }
        assertAll(
            { assertEquals(listOf(found(peer("tablet", address = "10.0.0.30")), lost("tablet")), seen.takeLast(2)) },
            { assertEquals(emptyList(), nsd.followed.toList()) },
        )
    }

    /** Before Android 13, two networks are told apart only by the count. */
    @Test
    fun aPeerFoundTwiceIsLostTheSecondTime() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val seen = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        val search = nsd.searches.single()
        repeat(2) { search.finds(tablet) }
        settle()
        nsd.tell(tablet, peer("tablet"))
        search.loses(tablet)
        settle()
        assertEquals(listOf<PeerSighting>(found(peer("tablet"))), seen.toList())
        search.loses(tablet)
        search.loses(tablet) // and once more than there is to lose
        settle()
        assertEquals(listOf(found(peer("tablet")), lost("tablet")), seen.toList())
        search.finds(tablet)
        settle()
        nsd.tell(tablet, peer("tablet"))
        settle()
        assertEquals(3, seen.size)
    }

    @Test
    fun aSearchThatFailsLosesEverybodyAndIsStartedAgain() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val seen = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        nsd.searches.single().finds(tablet)
        settle()
        nsd.tell(tablet, peer("tablet"))
        settle()
        nsd.searches.single().fail()
        settle(2.seconds)
        nsd.searches.last().finds(tablet)
        settle()
        nsd.tell(tablet, peer("tablet"))
        settle()
        assertAll(
            { assertEquals(2, nsd.searches.size) },
            { assertEquals(listOf(found(peer("tablet")), lost("tablet"), found(peer("tablet"))), seen.toList()) },
        )
    }

    /** `NwPeerDiscoverySource` does not start a browse again, so this one must neither give up nor spin. */
    @Test
    fun aSearchThatIsRefusedIsTriedAgainEverMoreSlowly() = runTest {
        var asked = 0
        val fake = FakeNsd(backgroundScope)
        val nsd = object : Nsd by fake {
            override fun discover(serviceType: String, report: (DiscoveryEvent) -> Unit): NsdTask {
                asked++
                return fake.discover(serviceType, report)
            }
        }
        fake.refusal = IllegalArgumentException("no")
        val seen = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        settle(1.hours)
        assertTrue(asked in 100..125, "asked $asked times in an hour")
        fake.refusal = null
        settle(30.seconds)
        fake.searches.single().finds(tablet)
        settle()
        fake.tell(tablet, peer("tablet"))
        settle()
        assertEquals(listOf<PeerSighting>(found(peer("tablet"))), seen.toList())
    }

    @Test
    fun stoppingABrowseStopsAllOfItEvenIfAndroidJustDid() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val browsing = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        nsd.searches.single().finds(tablet)
        settle()
        assertEquals(listOf(tablet), nsd.followed.toList())
        browsing.job.cancelAndJoin()
        assertAll(
            { assertFalse(nsd.searches.single().isRunning) },
            { assertEquals(emptyList(), nsd.followed.toList()) },
        )
        // Stopped by Android in the moment before, so that stopping it throws.
        val second = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        nsd.searches.last().stop()
        second.job.cancelAndJoin()
        assertTrue(second.job.isCancelled)
    }

    @Test
    fun aServiceThatCouldNotBeFollowedIsTriedAgain() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val seen = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        nsd.searches.single().finds(tablet)
        settle()
        nsd.refuseToFollow(tablet)
        settle()
        assertEquals(emptyList(), nsd.followed.toList())
        settle(10.seconds)
        nsd.tell(tablet, peer("tablet"))
        settle()
        assertIs<PeerSighting.Found>(seen.single())
    }

    /** Earlier failures must not slow the return of a service that had been followed after them. */
    @Test
    fun aServiceThatWasFollowedIsTriedAgainSoonAfterItFails() = runTest {
        val nsd = FakeNsd(backgroundScope)
        collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        nsd.searches.single().finds(tablet)
        settle()
        suspend fun TestScope.untilFollowedAgain(): Long {
            val before = currentTime
            while (tablet !in nsd.followed) settle()
            return currentTime - before
        }
        repeat(4) {
            nsd.refuseToFollow(tablet)
            settle()
            untilFollowedAgain()
        }
        nsd.tell(tablet, peer("tablet"))
        settle(ASK_AGAIN)
        nsd.refuseToFollow(tablet)
        settle()
        val waited = untilFollowedAgain()
        assertTrue(waited <= (TURN + 2.seconds).inWholeMilliseconds, "waited $waited ms")
    }

    /** Anybody on the network can make up names. They must not cost the phone more than so much, or hide a peer. */
    @Test
    fun anyNumberOfNamesWithNobodyBehindThemHideNobody() = runTest {
        val nsd = FakeNsd(backgroundScope)
        val seen = collecting(NsdDiscovery(nsd).browse(SERVICE_TYPE))
        val search = nsd.searches.single()
        repeat(FOLLOWED_AT_ONCE * 2) { search.finds(service("nobody-$it")) }
        search.finds(tablet)
        settle()
        val atFirst = nsd.followed.size
        val sharesTheFirst = tablet in nsd.followed
        val before = currentTime
        while (tablet !in nsd.followed && currentTime - before < 60_000) settle()
        val waited = currentTime - before
        nsd.tell(tablet, peer("tablet"))
        settle()
        assertAll(
            { assertTrue(waited <= (TURN * 2).inWholeMilliseconds, "it waited $waited ms, behind two rounds of others") },
            { assertEquals(FOLLOWED_AT_ONCE, atFirst) },
            { assertFalse(sharesTheFirst, "the rig: it has to wait for a place") },
            { assertEquals(listOf<PeerSighting>(found(peer("tablet"))), seen.toList()) },
        )
        // And it keeps its place, since it has answered.
        settle(TURN * 20)
        assertAll(
            { assertEquals(1, seen.size) },
            { assertTrue(tablet in nsd.followed) },
            { assertTrue(nsd.followed.size <= FOLLOWED_AT_ONCE) },
        )
    }
}
