@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.websocket

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A dial carrying a device proof goes only to the origin and path the proof names ([dialUrl]). The
 * proof is made out to the URL its weft was given, and the upgrade goes to the advertisement's URL:
 * a hostile advertisement naming its own URL would otherwise be handed a fresh proof for the real
 * hub, on the real hub's own unspent nonce, with the pass beside it, to relay.
 */
class DialBindingTest {
    @Test
    fun aDialToAnotherOriginOrPathThanItsProofsIsRefused(): TestResult = runTest {
        val context = dialer().dialContext(BOARD_URL)
        val elsewhere = listOf(
            "wss://hostile.example/board",
            "wss://boards.example/other",
            "wss://boards.example:8443/board",
            "ws://boards.example/board",
            "wss://boards.example/board/",
        )
        val refusals = elsewhere.map { url -> url to refusalOf { context.dialUrl(url, PEER) } }
        assertAll(
            *refusals.map { (url, refusal) ->
                { assertContains(refused(refusal, url).message.orEmpty(), "proof", message = "the refusal says why, for $url") }
            }.toTypedArray(),
        )
    }

    @Test
    fun theSameTargetSpelledAnotherWayIsTheSameDial(): TestResult = runTest {
        val context = dialer().dialContext(BOARD_URL)
        val same = listOf(BOARD_URL, "wss://Boards.Example/board", "wss://boards.example:443/board", "wss://boards.example/board?room=1")
        assertAll(
            *same.map { url -> { assertTrue(context.dialUrl(url, PEER).startsWith(url), "a dial to $url goes ahead") } }.toTypedArray(),
        )
    }

    @Test
    fun aHubDialIsBoundTheSameWay(): TestResult = runTest {
        val dial = dialer().hubDialContext(BOARD_URL, ActAs.Device, "tab-1")
        refused(refusalOf { dial.dialContext.dialUrl(HOSTILE_URL, dial.peerId) }, HOSTILE_URL)
    }

    @Test
    fun aDialWithNoProofGoesAnywhere() {
        val plain = WebSocketDialContext(queryParams = mapOf("token" to "t"))
        assertEquals("$HOSTILE_URL?token=t&peer=p", plain.dialUrl(HOSTILE_URL, PEER))
    }

    @Test
    fun aProofThatIsNoProofIsRefused() {
        val garbled = WebSocketDialContext(queryParams = mapOf(DeviceProofDialer.PROOF_QUERY_PARAM to "AAAA"))
        assertFailsWith<IllegalArgumentException> { garbled.dialUrl(BOARD_URL, PEER) }
    }

    private fun dialer() = DeviceProofDialer(fakeKeyStore(DEVICE), fakeDeviceKey(HOST).id, ROOM) { "nonce".encodeToByteArray() }

    /** What [block] refused with, or `null` when it went ahead. Nothing in [block] suspends. */
    private fun refusalOf(block: () -> Any?): IllegalArgumentException? =
        try {
            block()
            null
        } catch (refusal: IllegalArgumentException) {
            refusal
        }

    private fun refused(refusal: IllegalArgumentException?, url: String): IllegalArgumentException =
        refusal ?: throw AssertionError("a dial to $url went ahead with a proof made out to $BOARD_URL")

    private companion object {
        const val BOARD_URL = "wss://boards.example/board"
        const val HOSTILE_URL = "wss://hostile.example/board"
        const val ROOM = "board-1"
        const val DEVICE = 1
        const val HOST = 2
        val PEER = PeerId("p")
    }
}
