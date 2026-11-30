@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.websocket

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [DeviceProofDialer] on the fake key scheme, so every target, wasmJs included, runs it on virtual
 * time with no WebCrypto promise to wait on. The nonce fetch is a lambda: no HTTP.
 */
class DeviceProofDialerTest {
    private val host = fakeDeviceKey(HOST)
    private val otherHost = fakeDeviceKey(OTHER_HOST)

    @Test
    fun twoDialsFetchTwoNoncesAndSignEach(): TestResult = runTest {
        val asked = mutableListOf<String>()
        val dialer = DeviceProofDialer(fakeKeyStore(DEVICE), host.id, ROOM) { url ->
            asked += url
            "nonce-${asked.size}".encodeToByteArray()
        }

        val first = proofIn(dialer.dialContext(BOARD_URL))
        val second = proofIn(dialer.dialContext(BOARD_URL))

        assertAll(
            { assertEquals(listOf(BOARD_URL, BOARD_URL), asked, "one fetch per dial, for the URL dialled") },
            { assertEquals("nonce-1", first.nonce.decodeToString(), "the first dial answers the first nonce") },
            { assertEquals("nonce-2", second.nonce.decodeToString(), "the second dial answers a nonce of its own") },
        )
    }

    @Test
    fun theAudienceIsTheDialledOriginWhateverTheNonceResponseSays(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        // The server's answer names another origin: a hostile server relaying the real one's nonce.
        val dialer = DeviceProofDialer(store, host.id, ROOM) { "https://real.example".encodeToByteArray() }

        val cases = listOf(
            "wss://hostile.example/board?x=1" to ("https://hostile.example" to "/board"),
            "ws://Hub.Example:8080/a/b" to ("http://hub.example:8080" to "/a/b"),
            "wss://hub.example:443" to ("https://hub.example" to "/"),
            "https://hub.example:8443/proof" to ("https://hub.example:8443" to "/proof"),
        )
        val proofs = cases.map { (url, _) -> proofIn(dialer.dialContext(url)) }
        val device = store.deviceKey().id

        assertAll(
            *cases.zip(proofs).flatMap { (case, proof) ->
                val (url, expected) = case
                listOf<() -> Unit>(
                    { assertEquals(expected.first, proof.audience, "audience of $url") },
                    { assertEquals(expected.second, proof.resource, "resource of $url") },
                    { assertEquals(device, proof.subject, "subject of $url") },
                )
            }.toTypedArray(),
        )
    }

    /**
     * A path the client engine would rewrite before sending is refused before any nonce is fetched
     * (#3827): the proof would name one resource and the request another, a permanent WrongAudience.
     * Each row is one way an engine or normaliser rewrites a path.
     */
    @Test
    fun aPathTheEngineWouldRewriteIsRefusedBeforeAnyNonceIsFetched(): TestResult = runTest {
        val asked = mutableListOf<String>()
        val dialer = DeviceProofDialer(fakeKeyStore(DEVICE), host.id, ROOM) { url -> asked += url; byteArrayOf(1) }
        val rewritten = listOf(
            "wss://boards.example/board/café", // non-ASCII: encoded to %C3%A9
            "wss://boards.example/board/a b", // a space: encoded to %20
            "wss://boards.example/board/a\"b", // a character outside pchar: encoded
            "wss://boards.example/board/a|b", // likewise
            "wss://boards.example/board/./x", // a `.` segment: resolved away
            "wss://boards.example/a/../board", // a `..` segment: resolved away
            "wss://boards.example/board/..", // a trailing `..` segment
            "wss://boards.example/a/%2E%2E/board", // an encoded `..`: browsers resolve it too
            "wss://boards.example/a/%2e%2e/board", // likewise, in lower case
            "wss://boards.example/board/%41", // an encoded unreserved character: decoded by a normaliser
            "wss://boards.example/board/caf%c3%a9", // lower-case hex: upper-cased by a normaliser
            "wss://boards.example/board/%G1", // not hex: some engines encode the `%`, some send it
            "wss://boards.example/board/%4", // a truncated escape
            "wss://boards.example/board/%", // a trailing `%`
        )

        // Each row catches whatever it throws, so one row's wrong exception type reds that row alone.
        val refusals = rewritten.map { url ->
            url to try {
                dialer.dialContext(url)
                null
            } catch (thrown: Throwable) {
                currentCoroutineContext().ensureActive()
                thrown
            }
        }

        assertAll(
            { assertEquals(emptyList<String>(), asked, "no nonce is fetched for a refused dial") },
            *refusals.map { (url, thrown) ->
                {
                    val refused = assertIs<IllegalArgumentException>(thrown, "refused as an IllegalArgumentException: $url")
                    assertContains(refused.message.orEmpty(), "already percent-encoded", message = "the refusal says how to fix $url")
                }
            }.toTypedArray(),
        )
    }

    /**
     * The control for the refusals above: a path already in the form every engine sends unchanged is
     * signed exactly as written, reserved characters and upper-case escapes included.
     */
    @Test
    fun aPathAlreadyEncodedIsSignedAsWritten(): TestResult = runTest {
        val dialer = DeviceProofDialer(fakeKeyStore(DEVICE), host.id, ROOM, someNonce)
        val paths = listOf(
            "/board/caf%C3%A9",
            "/board/a%20b",
            "/a%2Fb/%25",
            "/a;b=c,d/@x:y!\$&'()*+",
            "/-._~/a..b/.well-known/...",
            "/a//b/",
        )

        val resources = paths.map { path -> proofIn(dialer.dialContext("wss://boards.example$path?q=é")).resource }

        assertEquals(paths, resources)
    }

    @Test
    fun onlyTheNamedIssuersPassForTheRoomIsPresented(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val device = store.deviceKey().id
        val named = Grant.issue(host, device, GrantScope.AnyRoomOfIssuer, issuedAt = 10, notAfter = Grant.NO_EXPIRY)
        // Newer than the named issuer's pass, so a dialer that presents the newest pass it holds,
        // or the first, presents one of these instead.
        val otherIssuers = Grant.issue(otherHost, device, GrantScope.AnyRoomOfIssuer, issuedAt = 20, notAfter = Grant.NO_EXPIRY)
        val otherRoom = Grant.issue(host, device, GrantScope.Room("another-board"), issuedAt = 30, notAfter = Grant.NO_EXPIRY)
        listOf(otherIssuers, named, otherRoom).forEach { store.keepGrant(it) }

        val presented = passIn(DeviceProofDialer(store, host.id, ROOM, someNonce).dialContext(BOARD_URL))
        val held = store.grants().size
        val strangerPass = DeviceProofDialer(store, fakeDeviceKey(STRANGER_HOST).id, ROOM, someNonce).dialContext(BOARD_URL)

        assertAll(
            { assertEquals(3, held, "the store holds all three passes") },
            { assertEquals(named, presented, "the named issuer's pass covering this room") },
            {
                assertNull(
                    strangerPass.queryParams[DeviceProofDialer.PASS_QUERY_PARAM],
                    "no pass from an issuer the device holds none from",
                )
            },
        )
    }

    @Test
    fun ofTheNamedIssuersTwoPassesForTheRoomTheNewerIsPresented(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val device = store.deviceKey().id
        val everyRoom = Grant.issue(host, device, GrantScope.AnyRoomOfIssuer, issuedAt = 10, notAfter = Grant.NO_EXPIRY)
        val thisRoom = Grant.issue(host, device, GrantScope.Room(ROOM), issuedAt = 40, notAfter = Grant.NO_EXPIRY)
        store.keepGrant(thisRoom)
        store.keepGrant(everyRoom)

        val presented = passIn(DeviceProofDialer(store, host.id, ROOM, someNonce).dialContext(BOARD_URL))

        assertEquals(thisRoom, presented)
    }

    private fun proofIn(context: WebSocketDialContext): DeviceProof {
        val wire = assertNotNull(context.queryParams[DeviceProofDialer.PROOF_QUERY_PARAM], "the dial carries a proof")
        return assertNotNull(DeviceProof.decode(DeviceProofDialer.WIRE_BASE64.decode(wire)), "the proof decodes")
    }

    private fun passIn(context: WebSocketDialContext): Grant {
        val wire = assertNotNull(context.queryParams[DeviceProofDialer.PASS_QUERY_PARAM], "the dial carries a pass")
        return assertNotNull(Grant.decode(DeviceProofDialer.WIRE_BASE64.decode(wire)), "the pass decodes")
    }

    private companion object {
        const val DEVICE = 1
        const val HOST = 2
        const val OTHER_HOST = 3
        const val STRANGER_HOST = 4
        const val ROOM = "board-1"
        const val BOARD_URL = "wss://boards.example/board"

        val someNonce: suspend (String) -> ByteArray = { byteArrayOf(1, 2, 3) }
    }
}

