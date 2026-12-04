package us.tractat.kuilt.websocket

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which close codes a [KtorHubLinkLoom] reads as a hub's refusal ([hubRefusalOf]). */
class HubRefusalTest {
    /** Every hub code is its own refusal, on a dial with a graph frame or without one. */
    @Test
    fun everyHubCodeIsItsOwnRefusal() {
        val rows = HubCloseCode.entries.flatMap { code -> listOf(true, false).map { graph -> code to graph } }
        assertAll(*rows.map { (code, graph) -> { assertEquals(code, hubRefusalOf(code.code, graph), "$code, graph sent: $graph") } }.toTypedArray())
    }

    /**
     * Ktor's 1009, a frame past the session's limit, is the graph frame refused for its size, but
     * only on a dial that sent one: on any other it is no refusal of the hub's.
     */
    @Test
    fun tooBigIsTheGraphOnlyWhenOneWasSent() {
        assertAll(
            { assertEquals(HubCloseCode.GraphTooLarge, hubRefusalOf(TOO_BIG, sentGraph = true)) },
            { assertNull(hubRefusalOf(TOO_BIG, sentGraph = false)) },
        )
    }

    /** A normal close, an internal error, an unassigned application code, and no close frame at all name no refusal. */
    @Test
    fun anyOtherCloseIsNoRefusal() {
        val others = listOf<Short?>(1000, 1001, 1011, 4000, 4401, 4999, null)
        val rows = others.flatMap { code -> listOf(true, false).map { graph -> code to graph } }
        assertAll(*rows.map { (code, graph) -> { assertNull(hubRefusalOf(code, graph), "$code, graph sent: $graph") } }.toTypedArray())
    }

    private companion object {
        const val TOO_BIG: Short = 1009
    }
}
