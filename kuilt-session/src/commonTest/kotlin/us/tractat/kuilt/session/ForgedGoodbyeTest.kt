@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What a host room does with a `Goodbye` its member did not say, or said before it came back (#4425).
 *
 * The host tells everyone else that the member left, over its own signature, so a `Goodbye` it wrongly takes
 * is a lie the host tells in good faith. Bob is here throughout, to say what the others hear. Every `Goodbye`
 * comes from Ann's own peer id, which anybody can write.
 */
class ForgedGoodbyeTest {
    private val ann = PeerId("ann")
    private val bob = PeerId("bob")
    private val annKey = fakeDeviceKey(1)

    private suspend fun TestScope.hosted(): RawHost = rawHost(setOf(ann, bob)).also { it.admit(bob, fakeDeviceKey(2), nonce = 9) }

    private fun RawHost.bobHeard(): List<News> = sentTo(bob).departuresOf(ann)

    private suspend fun after(challenge: Challenge, by: DeviceKey = annKey) = handGoodbye(AdmitMessage.Challenge(challenge.wire), by)

    @Test
    fun aGoodbyeAnotherKeySignedDropsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val host = hosted()
        val challenge = host.admit(ann, annKey, nonce = 1)
        host.say(ann, after(challenge, by = fakeDeviceKey(66)))
        host.say(ann, after(challenge, by = Impostor(annKey.id, fakeDeviceKey(66))))
        val (afterForged, heard) = host.member(ann) to host.bobHeard()
        host.say(ann, after(challenge))
        assertAll(
            { assertNotNull(afterForged, "Ann keeps her seat") },
            { assertEquals(emptyList(), heard, "and nobody is told she left") },
            { assertEquals(null, host.member(ann), "control: her own ends it") },
            { assertEquals(listOf<News>(News.Left), host.bobHeard(), "and Bob is told once") },
        )
    }

    /** Ann's link dropped as she said it. She came back to the very same seat, and then it arrived. */
    @Test
    fun aGoodbyeHeldBackUntilItsMemberIsBackDropsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val host = hosted()
        val old = after(host.admit(ann, annKey, nonce = 1))
        val seat = host.sentTo(ann).welcomesFor(ann).last().seat
        val again = host.admit(ann, annKey, nonce = 2)
        val sameSeat = host.sentTo(ann).welcomesFor(ann).last().seat
        host.say(ann, old)
        val (afterOld, heard) = host.member(ann) to host.bobHeard()
        host.say(ann, after(again))
        assertAll(
            { assertTrue(seat != null && seat == sameSeat, "rig: she came back to her own seat: $seat, $sameSeat") },
            { assertNotNull(afterOld, "the old one does not end it") },
            { assertEquals(emptyList(), heard) },
            { assertEquals(null, host.member(ann), "control: one said since she came back does") },
        )
    }

    /** She left, and said `Hello` again before the host heard it. The old seat ends, and the new exchange goes on. */
    @Test
    fun aGoodbyeFromBeforeAnOpenHelloEndsTheSeatAndNotTheExchange() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val host = hosted()
        val goodbye = after(host.admit(ann, annKey, nonce = 1))
        val first = host.sentTo(ann).welcomesFor(ann).last().seat
        host.say(ann, host.hello("ann", annKey.id, nonce = 2))
        val open = host.challengesTo(ann).last()
        host.say(ann, goodbye)
        val afterGoodbye = host.member(ann)
        host.say(ann, host.proof(open, annKey, ann))
        val second = host.sentTo(ann).welcomesFor(ann).last().seat
        assertAll(
            { assertEquals(null, afterGoodbye, "the seat she left is gone") },
            { assertEquals(listOf<News>(News.Left), host.bobHeard()) },
            { assertNotNull(host.member(ann), "and her proof seats her again") },
            { assertTrue(second != null && second != first, "in a new seat: $first, $second") },
        )
    }

    /**
     * Ann has said `Hello` and has no seat yet. A `Goodbye` ends that exchange, so that a proof already on
     * its way seats nobody, only when she signed it with the key that `Hello` named, after that very `Hello`.
     * Any other is ignored, and the end of the link says the rest.
     */
    @Test
    fun beforeASeatOnlyTheExchangesOwnGoodbyeEndsIt() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        suspend fun seatedAfter(goodbye: suspend (earlier: Challenge, open: Challenge) -> AdmitMessage.Goodbye): Boolean {
            val host = hosted()
            host.say(ann, host.hello("ann", annKey.id, nonce = 1))
            val earlier = host.challengesTo(ann).last()
            host.say(ann, host.hello("ann", annKey.id, nonce = 2))
            val open = host.challengesTo(ann).last()
            assertTrue(host.member(ann) == null && !earlier.joinerNonce.contentEquals(open.joinerNonce), "rig: a newer exchange is open, and nobody is seated")
            host.say(ann, goodbye(earlier, open))
            host.say(ann, host.proof(open, annKey, ann))
            return host.member(ann) != null
        }
        val anotherKeys = seatedAfter { _, open -> after(open, by = fakeDeviceKey(66)) }
        val anEarlierHellos = seatedAfter { earlier, _ -> after(earlier) }
        val itsOwn = seatedAfter { _, open -> after(open) }
        assertAll(
            { assertTrue(anotherKeys, "signed by another key: ignored") },
            { assertTrue(anEarlierHellos, "said after an earlier Hello: ignored") },
            { assertTrue(!itsOwn, "control: its own ends it, and the proof seats nobody") },
        )
    }
}
