@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What a joiner keeps of the challenges it answered for one Hello (#4917). `TwoCopiesOfOneHelloTest` has it in a room. */
class AnsweredHelloTest {
    private val nonce = bytes(1)

    private fun bytes(n: Int) = ByteArray(Challenge.NONCE_SIZE) { n.toByte() }

    private suspend fun challenge(hostNonce: Int, hello: ByteArray = nonce, signer: Int = 0): Challenge = Challenge.signV3(
        fakeDeviceKey(signer), null, "room", null, ProtocolVersion.SUPPORTED, ProtocolVersion.SUPPORTED, "host", "bob", hello, bytes(hostNonce),
    )

    @Test
    fun itKeepsTheNewestUpToTheLimit() = runTest {
        val all = (1..AnsweredHello.MAX_CHALLENGES + 2).map { challenge(it) }
        val hello = AnsweredHello(nonce)
        all.forEach(hello::answered)
        assertEquals(all.drop(2), hello.challenges)
    }

    @Test
    fun aRepeatedChallengeTakesNoSecondPlace() = runTest {
        val hello = AnsweredHello(nonce)
        val first = challenge(1)
        hello.answered(first)
        repeat(AnsweredHello.MAX_CHALLENGES + 1) { hello.answered(challenge(2)) }
        assertAll(
            { assertEquals(2, hello.challenges.size) },
            { assertEquals(first, hello.challenges.first(), "the other is not pushed out") },
        )
    }

    /** The nonce travels in the clear, so a stranger can repeat it under a key of his own. */
    @Test
    fun aChallengeThatRepeatsTheHostsNonceUnderAnotherKeyIsAnother() = runTest {
        val hello = AnsweredHello(nonce)
        hello.answered(challenge(1))
        hello.answered(challenge(1, signer = 66))
        assertEquals(listOf(fakeDeviceKey(0).id, fakeDeviceKey(66).id), hello.challenges.map { it.hostKey })
    }

    @Test
    fun onceClosedItTakesNoFurtherChallengeAndNoSecondWelcome() = runTest {
        val hello = AnsweredHello(nonce)
        hello.answered(challenge(1))
        hello.close()
        val another = challenge(2)
        assertAll(
            { assertFailsWith<IllegalStateException> { hello.answered(another) } },
            { assertFailsWith<IllegalStateException> { hello.close() } },
        )
    }

    @Test
    fun aChallengeForAnotherHelloDoesNotGoIn() = runTest {
        val other = challenge(1, hello = bytes(2))
        assertFailsWith<IllegalArgumentException> { AnsweredHello(nonce).answered(other) }
    }
}
