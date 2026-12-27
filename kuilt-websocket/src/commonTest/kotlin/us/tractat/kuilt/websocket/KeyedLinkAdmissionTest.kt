package us.tractat.kuilt.websocket

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a browser checks a key in a promise, and virtual time does not wait for one
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.LinkRejectedException
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.core.withPrincipal
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * [LinkAdmission.keyed] on a hub mesh: a link joins only when its principal is a device key and the
 * id it announces is a [KeyedPeerId] under that key. The keyed counterpart of `:kuilt-core`'s
 * `MeshAdmissionTest`, which holds the same rows for a consumer's own binding.
 *
 * Every spoke is a real [peerMesh] dialling the hub over a [connectionPair], so its Hello is
 * the real wire's. Its link nonce comes from a [Random] that answers one constant, which is how a
 * spoke is made to win, or lose, the hub's duplicate-link tiebreak.
 */
class KeyedLinkAdmissionTest {

    /**
     * Mallory's link proves key B and announces an id under key A, with a nonce made to win the
     * hub's dedup tiebreak against A's live link
     * ([controlADialUnderAnotherKeyWinsTheDedupLotteryUnderAcceptAll] proves it wins). Refused
     * before the lottery runs: A's link survives and keeps its traffic.
     */
    @Test
    fun aDialUnderAnotherKeyClaimingAKeyedIdIsRefusedBeforeTheDedupLottery() = inRealTime { dispatcher ->
        val keyA = DidKey.parse(KEY_A)
        val victim = KeyedPeerId(keyA, "tab-1").peerId
        val hub = hubMesh(LinkMemory(HUB), emptyList(), dispatcher, Random(0), admission = LinkAdmission.keyed())

        val victimSpoke = dial(hub, victim, Principal(keyA.value), LOSES_DEDUP, dispatcher)
        assertEquals(setOf(HUB, victim), hub.peers.value, "rig: the victim's link is live")

        val (attackerHubEnd, attackerFarEnd) = connectionPair()
        val attackerSpoke = async { runCatchingCancellable { peerMesh(LinkMemory(victim), listOf(attackerFarEnd), dispatcher, WINS_DEDUP) } }
        val rejection = assertFailsWith<LinkRejectedException> {
            hub.addLink(attackerHubEnd.withPrincipal(Principal(KEY_B)))
        }
        val attackerOutcome = attackerSpoke.await()

        // Read before the send below, so a displaced victim shows as a roster change, not a hang.
        val peersAfter = hub.peers.value
        val rosterAfter = hub.attestedPrincipals.value
        val victimGot = sendAndReceive(hub, victim, victimSpoke)

        assertAll(
            { assertEquals(victim, rejection.remoteId) },
            { assertTrue(rejection.attested, "the attacker's link WAS attested, just to another key") },
            { assertEquals(setOf(HUB, victim), peersAfter, "the refused dial must not disturb the roster") },
            { assertEquals(mapOf(victim to Principal(keyA.value)), rosterAfter, "the id stays key A's") },
            { assertContentEquals(PAYLOAD, victimGot, "the victim's live link must survive and keep its traffic") },
            { assertTrue(attackerOutcome.isFailure, "the attacker never gets a session") },
            { assertEquals(SeamState.Woven, hub.state.value, "a refused dial must not tear the hub") },
        )
    }

    /**
     * The control for [aDialUnderAnotherKeyClaimingAKeyedIdIsRefusedBeforeTheDedupLottery]: under
     * [LinkAdmission.AcceptAll] the same dial, with the same nonces, displaces A's link and takes its
     * traffic. So the refusal above comes from the check running before the tiebreak, not from the
     * attacker losing it.
     */
    @Test
    fun controlADialUnderAnotherKeyWinsTheDedupLotteryUnderAcceptAll() = inRealTime { dispatcher ->
        val keyA = DidKey.parse(KEY_A)
        val victim = KeyedPeerId(keyA, "tab-1").peerId
        val hub = hubMesh(LinkMemory(HUB), emptyList(), dispatcher, Random(0))

        dial(hub, victim, Principal(keyA.value), LOSES_DEDUP, dispatcher)
        val attackerSpoke = dial(hub, victim, Principal(KEY_B), WINS_DEDUP, dispatcher)
        val attackerGot = sendAndReceive(hub, victim, attackerSpoke)

        assertAll(
            { assertContentEquals(PAYLOAD, attackerGot, "the attacker's link displaced the victim's") },
            { assertEquals(mapOf(victim to Principal(KEY_B)), hub.attestedPrincipals.value) },
        )
    }

    @Test
    fun twoLabelsUnderOneKeyBothJoin() = inRealTime { dispatcher ->
        val keyA = DidKey.parse(KEY_A)
        val tab1 = KeyedPeerId(keyA, "tab-1").peerId
        val tab2 = KeyedPeerId(keyA, "tab-2").peerId
        val hub = hubMesh(LinkMemory(HUB), emptyList(), dispatcher, Random(0), admission = LinkAdmission.keyed())

        val spoke1 = dial(hub, tab1, Principal(keyA.value), LOSES_DEDUP, dispatcher)
        val spoke2 = dial(hub, tab2, Principal(keyA.value), WINS_DEDUP, dispatcher)
        val got1 = sendAndReceive(hub, tab1, spoke1)
        val got2 = sendAndReceive(hub, tab2, spoke2)

        assertAll(
            { assertEquals(setOf(HUB, tab1, tab2), hub.peers.value) },
            { assertEquals(mapOf(tab1 to Principal(keyA.value), tab2 to Principal(keyA.value)), hub.attestedPrincipals.value) },
            { assertContentEquals(PAYLOAD, got1, "tab 1 keeps its own link") },
            { assertContentEquals(PAYLOAD, got2, "tab 2 has a link of its own") },
        )
    }

    @Test
    fun anUnattestedLinkClaimingAKeyedIdIsRefused() = inRealTime { dispatcher ->
        val claimed = KeyedPeerId(DidKey.parse(KEY_A), "tab-1").peerId
        val hub = hubMesh(LinkMemory(HUB), emptyList(), dispatcher, Random(0), admission = LinkAdmission.keyed())

        val (hubEnd, farEnd) = connectionPair()
        val spoke = async { runCatchingCancellable { peerMesh(LinkMemory(claimed), listOf(farEnd), dispatcher, WINS_DEDUP) } }
        val rejection = assertFailsWith<LinkRejectedException> { hub.addLink(hubEnd) }
        val outcome = spoke.await()

        assertAll(
            { assertEquals(claimed, rejection.remoteId) },
            { assertFalse(rejection.attested, "rig: the link carried no principal") },
            { assertEquals(setOf(HUB), hub.peers.value) },
            { assertTrue(hub.attestedPrincipals.value.isEmpty()) },
            { assertTrue(outcome.isFailure, "the refused end never gets a session") },
        )
    }

    /** Admit a spoke announcing [claimedId] on a link attested as [principal]; return its mesh. */
    private suspend fun CoroutineScope.dial(
        hub: Mesh,
        claimedId: PeerId,
        principal: Principal,
        nonces: Random,
        dispatcher: CoroutineDispatcher,
    ): Mesh {
        val (hubEnd, farEnd) = connectionPair()
        val spoke: Deferred<Mesh> = async { peerMesh(LinkMemory(claimedId), listOf(farEnd), dispatcher, nonces) }
        hub.addLink(hubEnd.withPrincipal(principal))
        return spoke.await()
    }

    /**
     * Send [PAYLOAD] from [hub] to [to], and what [spoke] received for it, or `null` if nothing came
     * within a bound — so a displaced link reads as a failed assertion, not a hung test.
     */
    private suspend fun CoroutineScope.sendAndReceive(hub: Mesh, to: PeerId, spoke: Mesh): ByteArray? {
        val received = async { withTimeoutOrNull(RECEIVE_BOUND) { spoke.incoming.first() } }
        hub.sendTo(to, PAYLOAD)
        return received.await()?.let(Swatch::toByteArray)
    }

    /**
     * On the real clock. A browser checks a key in a promise, which virtual time does not wait for: it would jump to
     * the greeting's limit while the hub is still deciding.
     */
    private fun inRealTime(body: suspend CoroutineScope.(CoroutineDispatcher) -> Unit): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { withContext(Dispatchers.Default) { body(Dispatchers.Default) } }

    private companion object {
        val HUB = PeerId("hub")
        val PAYLOAD = byteArrayOf(9, 8, 7)
        val RECEIVE_BOUND = 5.seconds

        /** All-zero nonces: the lowest possible, so this spoke's link wins the hub's dedup tiebreak. */
        val WINS_DEDUP: Random get() = ConstantRandom(0)

        /** All-ones nonces: the highest possible, so this spoke's link loses the tiebreak. */
        val LOSES_DEDUP: Random get() = ConstantRandom(-1)
    }

    /** A [Random] whose every bit is the sign of [word], so every nonce it draws is one constant. */
    private class ConstantRandom(private val word: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = if (bitCount == 0) 0 else word ushr (32 - bitCount)
    }
}
