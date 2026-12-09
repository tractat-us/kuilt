package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.test.assertAll
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * A hub link loom says its derived ids are per room unless the app names its hub, reports a named hub
 * in one form however it was spelled, and dials no other hub (#4283).
 */
class HubIdScopeTest {
    private val httpClient = HttpClient(OkHttp) { install(ClientWebSockets) }

    @AfterTest
    fun tearDown() {
        httpClient.close()
    }

    private val hub = DerivedIdScope.PerHub("wss://Hub.Example:443/ws")

    @Test
    fun perRoomUnlessTheAppNamesItsHub() {
        assertAll(
            { assertEquals(DerivedIdScope.PerRoom, KtorClientLoom(httpClient).capability().derivedIdScope) },
            { assertEquals(DerivedIdScope.PerRoom, hubLink(DerivedIdScope.PerRoom) { error("never dialled") }.capability().derivedIdScope) },
            { assertEquals(DerivedIdScope.PerRoom, KtorMeshClientLoom(httpClient).capability().derivedIdScope, "a loom that takes no scope stays per room") },
        )
    }

    /** Two spellings of one hub are one scope: the origin and path a device proof names. */
    @Test
    fun aNamedHubIsReportedByItsOriginAndPath() {
        val expected = DerivedIdScope.PerHub("https://hub.example/ws")
        assertAll(
            { assertEquals(expected, KtorClientLoom(httpClient, derivedIds = hub).capability().derivedIdScope) },
            { assertEquals(expected, KtorClientLoom(httpClient, derivedIds = DerivedIdScope.PerHub("wss://hub.example/ws?ticket=1")).capability().derivedIdScope) },
            { assertEquals(expected, hubLink(hub) { error("never dialled") }.capability().derivedIdScope) },
        )
    }

    @Test
    fun aHubNamedByNoUrlIsRefusedAtConstruction() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { KtorClientLoom(httpClient, derivedIds = DerivedIdScope.PerHub("hub-1")) } },
            { assertFailsWith<IllegalArgumentException> { hubLink(DerivedIdScope.PerHub("hub-1")) { error("never dialled") } } },
        )
    }

    /** A link declared for one hub refuses another before its weft is asked for a dial. */
    @Test
    fun aLinkDeclaredForOneHubDialsNoOther() = runTest {
        var asked = 0
        val client = KtorClientLoom(httpClient, weft = { asked++; WebSocketDialContext() }, derivedIds = hub)
        val link = hubLink(hub) { asked++; error("never dialled") }
        val elsewhere = Rendezvous.Existing(WebSocketAdvertisement(url = "wss://other.example/ws", serverPeerId = PeerId("hub"), sessionName = "t"))

        val fromClient = assertFailsWith<IllegalArgumentException> { client.weave(elsewhere) }
        val fromLink = assertFailsWith<IllegalArgumentException> { link.weave(elsewhere) }

        assertAll(
            { assertTrue("dials only that hub" in fromClient.message.orEmpty(), "refused for its hub: ${fromClient.message}") },
            { assertTrue("dials only that hub" in fromLink.message.orEmpty(), "refused for its hub: ${fromLink.message}") },
            { assertEquals(0, asked, "nothing was dialled") },
        )
    }

    /**
     * The declared hub, spelled another way, passes the guard and reaches the weft: a guard that
     * refused every dial, or compared the raw strings, would never ask it.
     */
    @Test
    fun aLinkDeclaredForOneHubDialsThatHubHoweverItIsSpelled() = runTest {
        var clientAsked = 0
        var linkAsked = 0
        val client = KtorClientLoom(httpClient, weft = { clientAsked++; throw WeftReached() }, derivedIds = hub)
        val link = hubLink(hub) { linkAsked++; throw WeftReached() }
        // Declared as `wss://Hub.Example:443/ws`; dialled without the default port and in lower case.
        val sameHub = Rendezvous.Existing(WebSocketAdvertisement(url = "wss://hub.example/ws", serverPeerId = PeerId("hub"), sessionName = "t"))

        val fromClient = runCatchingWeft { client.weave(sameHub) }
        val fromLink = runCatchingWeft { link.weave(sameHub) }

        assertAll(
            { assertIs<WeftReached>(fromClient, "the client loom let the dial through: $fromClient") },
            { assertEquals(1, clientAsked, "the client loom asked its weft") },
            { assertIs<WeftReached>(fromLink, "the hub link let the dial through: $fromLink") },
            { assertEquals(1, linkAsked, "the hub link asked its weft") },
        )
    }

    private class WeftReached : RuntimeException("the weft was asked for a dial")

    /** What [weave] threw, so each loom's outcome is asserted on its own; it never returns a seam here. */
    private suspend fun runCatchingWeft(weave: suspend () -> Unit): Throwable? =
        try {
            weave()
            null
        } catch (e: WeftReached) {
            e
        } catch (e: IllegalArgumentException) {
            e
        }

    private fun hubLink(scope: DerivedIdScope, weft: suspend () -> HubDialContext): KtorHubLinkLoom =
        KtorHubLinkLoom(httpClient, StandardTestDispatcher(), weft = weft, derivedIds = scope)
}
