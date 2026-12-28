package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalAttested
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.identity.DeviceProofVerdict
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.ProofNonces
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.closingAll
import us.tractat.kuilt.test.withoutJobOrHandler
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PASS_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PROOF_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * The Ktor glue for a device proof (#3780), on `testApplication`: the nonce route,
 * [deviceProof] on a plain request, and [KtorDeviceProof.principal] on a hub upgrade, each over a
 * real [DeviceProofGate] and a real [DeviceProofDialer].
 */
class KtorDeviceProofTest {

    @Test
    fun aGoodUpgradePutsTheProvenKeyOnTheHubRoster() =
        testApplication {
            val server = Server.create()
            val device = server.deviceHoldingAPass()
            val key = device.deviceKey().id
            val newcomers = mutableListOf<DidKey>()
            val source = KtorConnectionSource(
                application,
                HUB_PATH,
                principalExtractor = KtorDeviceProof.principal(server.gate, { newcomers += it; false }, server.wall),
            )
            application.routing { deviceProofNonce(server.gate) }
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val hub = hubMesh(LinkMemory(HUB_ID), emptyList(), dispatcher, Random(1L))
            val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            scope.launch { hub.addLink(source.accept()) }
            val dialer = dialerFor(device, server, client)
            val loom = spoke(dispatcher) { dialer.dialContext(HUB_URL) }

            closingAll(scope) {
                loom.weave(Rendezvous.Existing(advertisement(HUB_URL)))
                val roster = withTimeout(5_000) { hub.attestedPrincipals.first { CLIENT_ID in it } }
                assertAll(
                    { assertEquals(Principal(key.value), roster[CLIENT_ID], "the proven key is the link's principal") },
                    { assertEquals(emptyList<DidKey>(), newcomers, "a device with a valid pass is not asked about as a newcomer") },
                )
            }
        }

    /**
     * The weft answers one dial context, fetched once, so the second dial replays the first's query.
     * The rig: both upgrades really carried a proof, the same one, and the first was proven — so the
     * second's `null` is the replay refused, not a proof that never arrived.
     */
    @Test
    fun theSameUrlDialledTwiceGetsNoPrincipalTheSecondTime() =
        testApplication {
            val server = Server.create()
            val device = server.deviceHoldingAPass()
            val key = device.deviceKey().id
            val presented = mutableListOf<String?>()
            val extractor = KtorDeviceProof.principal(server.gate, { false }, server.wall)
            val source = KtorConnectionSource(application, HUB_PATH) { call ->
                presented += call.request.queryParameters[PROOF_QUERY_PARAM]
                extractor(call)
            }
            application.routing { deviceProofNonce(server.gate) }
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val once = dialerFor(device, server, client).dialContext(HUB_URL)
            val loom = spoke(dispatcher) { once }

            closingAll(scope) {
                val first = acceptOne(scope, source, loom, HUB_URL)
                val second = acceptOne(scope, source, loom, HUB_URL)
                assertAll(
                    { assertEquals(2, presented.size, "rig: both dials reached the extractor") },
                    { assertEquals(presented[0], presented[1], "rig: the second dial presented the first's proof") },
                    { assertEquals(Principal(key.value), first, "the first dial is proven") },
                    { assertNull(second, "the replayed dial gets no principal") },
                )
            }
        }

    /**
     * A version-1 device proof, the form every build before protocol 17 signed for a device dialling
     * as itself, is refused `Malformed` (personas Task 10.1), on a fresh nonce and under a good
     * signature. The control is the same device's proof as this build signs it, version 2, proven.
     */
    @Test
    fun aVersion1ProofIsMalformed() =
        testApplication {
            val server = Server.create()
            routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) { call.respondText(call.deviceProof(server.gate, server.wall).toString()) }
            }
            val device = DeviceKey.generate()
            suspend fun get(proof: ByteArray): String =
                client.get("$BOARD_PATH?$PROOF_QUERY_PARAM=${WIRE_BASE64.encode(proof).encodeURLParameter()}").bodyAsText()
            val v1 = get(legacyV1DeviceProof(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)))
            val current = get(DeviceProof.sign(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)).wire)
            assertAll(
                { assertEquals("Malformed", v1, "a version-1 proof") },
                { assertEquals("Proven(key=${device.id.value}, pass=null)", current, "control: this build's proof") },
            )
        }

    /**
     * Every row of the status table, on a plain `GET`. The route answers the refusal's
     * [refusalStatus] with the verdict as its body, so each row asserts the verdict it reached as well
     * as the status: a 401 row that reached the wrong 401 verdict fails.
     */
    @Test
    fun anHttpCallAnswersEachStatusInTheTable() =
        testApplication {
            val server = Server.create(capacity = 3)
            val stranger = Server.create() // another server, whose nonces are unknown here
            routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) {
                    val verdict = call.deviceProof(server.gate, server.wall)
                    when (val status = verdict?.refusalStatus) {
                        null -> call.respondText(verdict?.toString() ?: "no proof", status = HttpStatusCode.OK)
                        else -> call.respondText(verdict.toString(), status = status)
                    }
                }
            }
            val device = DeviceKey.generate()
            val pass = server.passFor(device.id)
            val nonceResponse = client.get(KtorDeviceProof.NONCE_PATH)
            val nonceBody = nonceResponse.bodyAsText()
            suspend fun proof(audience: String = AUDIENCE, resource: String = BOARD_PATH, nonce: ByteArray? = null) =
                DeviceProof.sign(device, audience, resource, nonce ?: server.fetchNonce(client)).wire
            suspend fun get(
                proof: ByteArray?,
                pass: String? = null,
                rawProof: String? = null,
                doubled: String? = null,
            ): Pair<HttpStatusCode, String> {
                val query = listOfNotNull(
                    (rawProof ?: proof?.let(WIRE_BASE64::encode))?.let { PROOF_QUERY_PARAM to it },
                    pass?.let { PASS_QUERY_PARAM to it },
                ).flatMap { (name, value) -> List(if (name == doubled) 2 else 1) { "$name=${value.encodeURLParameter()}" } }
                    .joinToString("&")
                val response = client.get("$BOARD_PATH?$query")
                return response.status to response.bodyAsText()
            }
            val passWire = WIRE_BASE64.encode(pass.wire)

            val held2 = proof() // presented with a doubled pass first, so its nonce must survive that
            val held = proof() // presented with a malformed pass first, so its nonce must survive that
            val rows = listOf(
                "no proof" to get(null),
                "undecodable proof" to get(null, rawProof = "AAAA"),
                "proof not base64url" to get(null, rawProof = "*!*"),
                "malformed pass" to get(held, pass = "AAAA"),
                "the held proof, after the malformed pass" to get(held, pass = passWire),
                "proof given twice" to get(proof(), doubled = PROOF_QUERY_PARAM),
                "pass given twice" to get(held2, pass = passWire, doubled = PASS_QUERY_PARAM),
                "the held proof, after the doubled pass" to get(held2, pass = passWire),
                "wrong audience" to get(proof(audience = "https://elsewhere.example")),
                "wrong resource" to get(proof(resource = "/another")),
                "another server's nonce" to get(proof(nonce = stranger.gate.issueNonce())),
                "bad signature" to get(proof().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }),
            )
            val replayed = proof()
            val replayRows = listOf(
                "first presentation, with no pass" to get(replayed),
                "replayed" to get(replayed),
            )
            val stale = proof() // fetched now, presented once a ttl has passed
            // capacity 3: `held`, `held2` and `replayed` are spent and still live, so a third spend is refused.
            val overloaded = "full spent set" to get(proof())
            server.time += ProofNonces.DEFAULT_TTL
            val expired = "expired nonce" to get(stale)

            val expected = listOf(
                HttpStatusCode.OK to "no proof",
                HttpStatusCode.BadRequest to "Malformed",
                HttpStatusCode.BadRequest to "Malformed",
                HttpStatusCode.BadRequest to "Malformed",
                HttpStatusCode.OK to "Proven(key=${device.id.value}, pass=Valid)",
                HttpStatusCode.BadRequest to "Malformed",
                HttpStatusCode.BadRequest to "Malformed",
                HttpStatusCode.OK to "Proven(key=${device.id.value}, pass=Valid)",
                HttpStatusCode.Unauthorized to "WrongAudience",
                HttpStatusCode.Unauthorized to "WrongAudience",
                HttpStatusCode.Unauthorized to "UnknownNonce",
                HttpStatusCode.Unauthorized to "BadSignature",
                HttpStatusCode.OK to "Proven(key=${device.id.value}, pass=null)",
                HttpStatusCode.Unauthorized to "Replayed",
                HttpStatusCode.ServiceUnavailable to "Overloaded",
                HttpStatusCode.Unauthorized to "ExpiredNonce",
            )
            val actual = rows + replayRows + overloaded + expired
            assertAll(
                { assertEquals(HttpStatusCode.OK, nonceResponse.status, "the nonce route answers") },
                { assertEquals("no-store", nonceResponse.headers[HttpHeaders.CacheControl], "a nonce is never cached") },
                {
                    assertEquals(
                        ProofNonces.NONCE_SIZE,
                        WIRE_BASE64.decode(nonceBody).size,
                        "the nonce is served as base64url",
                    )
                },
                { assertEquals(expected.size, actual.size, "every row of the table ran") },
                *actual.zip(expected).map { (row, want) ->
                    { assertEquals(want, row.second, row.first) }
                }.toTypedArray(),
            )
        }

    /**
     * A revoked device, and one with no pass at all, still prove their key, and are newcomers. The control arm dials before the
     * revocation and is proven without [KtorDeviceProof.principal]'s `newcomer` being asked; after
     * it, the same device is asked about, and gets a principal only where the predicate admits it.
     */
    @Test
    fun aRevokedOrPasslessKeysDialGetsNoPrincipalUnlessNewcomerAdmitsIt() =
        testApplication {
            val server = Server.create()
            val device = server.deviceHoldingAPass()
            val key = device.deviceKey().id
            val asked = mutableListOf<Pair<String, DidKey>>()
            val refusing = KtorConnectionSource(
                application,
                REFUSE_PATH,
                principalExtractor = KtorDeviceProof.principal(server.gate, { asked += REFUSE_PATH to it; false }, server.wall),
            )
            val admitting = KtorConnectionSource(
                application,
                ADMIT_PATH,
                principalExtractor = KtorDeviceProof.principal(server.gate, { asked += ADMIT_PATH to it; true }, server.wall),
            )
            application.routing { deviceProofNonce(server.gate) }
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val bare = InMemoryDeviceKeyStore() // holds no pass at all
            val bareKey = bare.deviceKey().id
            var dialer = dialerFor(device, server, client)
            var target = ""
            val loom = spoke(dispatcher) { dialer.dialContext(target) }
            suspend fun dial(source: KtorConnectionSource, url: String): Principal? {
                target = url
                return acceptOne(scope, source, loom, url)
            }

            closingAll(scope) {
                val beforeRevocation = dial(refusing, REFUSE_URL)
                val askedBefore = asked.toList()
                server.revocations.revoke(key, notBefore = NOW + 1)
                val refused = dial(refusing, REFUSE_URL)
                val admitted = dial(admitting, ADMIT_URL)
                dialer = dialerFor(bare, server, client)
                val bareRefused = dial(refusing, REFUSE_URL)
                val bareAdmitted = dial(admitting, ADMIT_URL)
                assertAll(
                    { assertEquals(Principal(key.value), beforeRevocation, "control: the unrevoked pass is proven") },
                    { assertEquals(emptyList<Pair<String, DidKey>>(), askedBefore, "control: a valid pass is not a newcomer") },
                    { assertNull(refused, "a revoked key the predicate refuses gets no principal") },
                    { assertEquals(Principal(key.value), admitted, "a revoked key the predicate admits gets its principal") },
                    { assertNull(bareRefused, "a key with no pass the predicate refuses gets no principal") },
                    { assertEquals(Principal(bareKey.value), bareAdmitted, "a key with no pass the predicate admits gets its principal") },
                    {
                        assertEquals(
                            listOf(REFUSE_PATH to key, ADMIT_PATH to key, REFUSE_PATH to bareKey, ADMIT_PATH to bareKey),
                            asked,
                            "rig: each revoked or pass-less dial asked about its key",
                        )
                    },
                )
            }
        }

    /**
     * The injected clock is the one a pass is checked against: a pass with a finite `notAfter` is
     * Valid at the server's wall, and Expired once the injected clock passes it. The gate's own
     * nonces run on the same clock, so the second proof is fetched after the move.
     */
    @Test
    fun aPassIsCheckedAgainstTheInjectedClock() =
        testApplication {
            val server = Server.create()
            val device = DeviceKey.generate()
            val expiring = Grant.issue(
                server.store.deviceKey(), device.id, GrantScope.AnyRoomOfIssuer,
                issuedAt = NOW, notAfter = NOW + 1_000,
            )
            val passWire = WIRE_BASE64.encode(expiring.wire)
            var verdict: DeviceProofVerdict? = null
            routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) {
                    verdict = call.deviceProof(server.gate, server.wall)
                    call.respondText("ok")
                }
            }
            suspend fun present(): DeviceProofVerdict? {
                val proof = DeviceProof.sign(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)).wire
                verdict = null
                client.get("$BOARD_PATH?$PROOF_QUERY_PARAM=${WIRE_BASE64.encode(proof).encodeURLParameter()}&$PASS_QUERY_PARAM=${passWire.encodeURLParameter()}")
                return verdict
            }
            val before = present()
            server.time += 2.seconds
            val after = present()
            assertAll(
                { assertEquals("Proven(key=${device.id.value}, pass=Valid)", before.toString(), "valid at the server's wall") },
                { assertEquals("Proven(key=${device.id.value}, pass=Expired)", after.toString(), "expired once the injected clock passes notAfter") },
            )
        }

    /**
     * A non-ASCII room path, dialled already percent-encoded, is proven (#3827): the resource the
     * [DeviceProofDialer] signs is the path the server reads off the request, byte for byte. The rig:
     * the server really saw the encoded path, not a decoded one that happens to match a decoded proof.
     */
    @Test
    fun anAlreadyEncodedPathIsProvenAtTheServer() =
        testApplication {
            val server = Server.create()
            val device = server.deviceHoldingAPass()
            val key = device.deviceKey().id
            var seenPath: String? = null
            var verdict: DeviceProofVerdict? = null
            routing {
                deviceProofNonce(server.gate)
                get("/board/{name}") {
                    seenPath = call.request.path()
                    verdict = call.deviceProof(server.gate, server.wall)
                    call.respondText("ok")
                }
            }
            val context = dialerFor(device, server, client).dialContext("$AUDIENCE$ENCODED_PATH")
            val query = context.queryParams.entries.joinToString("&") { (name, value) -> "$name=${value.encodeURLParameter()}" }

            client.get("$ENCODED_PATH?$query")

            assertAll(
                { assertEquals(ENCODED_PATH, seenPath, "rig: the server read the path still encoded") },
                { assertEquals("Proven(key=${key.value}, pass=Valid)", verdict.toString(), "the encoded path is proven") },
            )
        }

    /**
     * A device dialling an IPv6 address is proven at a gate that lists that origin as a browser writes
     * it, one pair of brackets (#4341). The gate compares the two strings exactly, so this is the
     * dialer's half and the server's half agreeing on one form.
     */
    @Test
    fun aDialToAnIpv6AddressIsProvenAtTheServer() =
        testApplication {
            val server = Server.create(audience = "http://[::1]:8080")
            val device = server.deviceHoldingAPass()
            val key = device.deviceKey().id
            var verdict: DeviceProofVerdict? = null
            routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) {
                    verdict = call.deviceProof(server.gate, server.wall)
                    call.respondText("ok")
                }
            }
            val context = dialerFor(device, server, client).dialContext("ws://[::1]:8080$BOARD_PATH")
            val query = context.queryParams.entries.joinToString("&") { (name, value) -> "$name=${value.encodeURLParameter()}" }

            client.get("$BOARD_PATH?$query")

            assertEquals("Proven(key=${key.value}, pass=Valid)", verdict.toString())
        }

    /**
     * Two reads of one call's proof give one verdict (#4223): an app's gate and the route behind it can
     * both ask. The verdict belongs to the call, so the same proof on another call is still a replay,
     * there too on both reads.
     */
    @Test
    fun aSecondReadOnOneCallGivesTheFirstVerdictAndAnotherCallIsAReplay() =
        testApplication {
            val server = Server.create()
            val reads = mutableListOf<DeviceProofVerdict?>()
            // The gate reads the engine's call, the route its own routing call: one request, two objects.
            application.intercept(ApplicationCallPipeline.Plugins) {
                if (context.request.path() == BOARD_PATH) reads += context.deviceProof(server.gate, server.wall)
            }
            application.routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) {
                    reads += call.deviceProof(server.gate, server.wall)
                    call.respondText("ok")
                }
            }
            val device = DeviceKey.generate()
            val url = boardUrl(DeviceProof.sign(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)), server.passFor(device.id))

            client.get(url)
            client.get(url)

            val proven = "Proven(key=${device.id.value}, pass=Valid)"
            assertEquals(listOf(proven, proven, "Replayed", "Replayed"), reads.map { it.toString() })
        }

    /**
     * Two reads that overlap on one call agree, and spend the nonce once. The server's key store holds
     * the first read after its spend and before its verdict, so the second read starts in the one
     * window where the nonce is spent and no verdict is known.
     */
    @Test
    fun twoOverlappingReadsOnOneCallAgree() =
        testApplication {
            val store = HeldKeyStore(InMemoryDeviceKeyStore())
            val server = Server.create(store = store)
            val device = DeviceKey.generate()
            val pass = server.passFor(device.id)
            var bothStarted = false
            var reads = emptyList<DeviceProofVerdict?>()
            routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) {
                    store.holding = true
                    coroutineScope {
                        val first = async { call.deviceProof(server.gate, server.wall) }
                        withTimeout(5_000) { store.reached.await() }
                        store.holding = false
                        val second = async(start = CoroutineStart.UNDISPATCHED) { call.deviceProof(server.gate, server.wall) }
                        // A second read that does not wait for the first has ended by then, as a replay.
                        withTimeoutOrNull(200) { second.join() }
                        bothStarted = !first.isCompleted
                        store.release.complete(Unit)
                        reads = awaitAll(first, second)
                    }
                    call.respondText("ok")
                }
            }

            client.get(boardUrl(DeviceProof.sign(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)), pass))

            val proven = "Proven(key=${device.id.value}, pass=Valid)"
            assertAll(
                { assertTrue(bothStarted, "rig: the second read started while the first was held") },
                { assertEquals(listOf(proven, proven), reads.map { it.toString() }) },
            )
        }

    /**
     * A verdict answers only the question it was asked. Two more gates share the first one's nonces:
     * one checks for another room, where the pass is no good, and one answers on another origin. A read
     * for either is judged afresh, and the nonce is spent, so neither hears `Proven`. So is a read
     * against another clock, which decides whether the pass has run out.
     */
    @Test
    fun aReadWithAnotherGateOrClockNeverHearsTheFirstVerdict() =
        testApplication {
            val server = Server.create()
            val otherRoom = server.gateFor(room = "board-2")
            val otherOrigin = server.gateFor(audience = "https://elsewhere.example")
            val otherClock = object : Clock by server.wall {}
            val reads = mutableListOf<DeviceProofVerdict?>()
            routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) {
                    reads += call.deviceProof(server.gate, server.wall)
                    reads += call.deviceProof(otherRoom, server.wall)
                    reads += call.deviceProof(otherOrigin, server.wall)
                    reads += call.deviceProof(server.gate, otherClock)
                    reads += call.deviceProof(server.gate, server.wall)
                    call.respondText("ok")
                }
            }
            val device = DeviceKey.generate()

            client.get(boardUrl(DeviceProof.sign(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)), server.passFor(device.id)))

            val proven = "Proven(key=${device.id.value}, pass=Valid)"
            assertEquals(listOf(proven, "Replayed", "WrongAudience", "Replayed", proven), reads.map { it.toString() })
        }

    /**
     * The path is part of the question too. An app can rewrite a call's URI between two reads, as a
     * plugin that strips a proxy's prefix does. The proof was made out to [BOARD_PATH], so once the
     * call is for `/admin` the kept `Proven` must not answer for it.
     */
    @Test
    fun aReadAfterTheCallsPathIsRewrittenNeverHearsTheFirstVerdict() =
        testApplication {
            val server = Server.create()
            val reads = mutableListOf<Pair<String, String>>()
            routing {
                deviceProofNonce(server.gate)
                get(BOARD_PATH) {
                    for (uri in listOf(BOARD_PATH, "/admin", BOARD_PATH)) {
                        call.mutableOriginConnectionPoint.uri = uri
                        reads += call.request.path() to call.deviceProof(server.gate, server.wall).toString()
                    }
                    call.respondText("ok")
                }
            }
            val device = DeviceKey.generate()

            client.get(boardUrl(DeviceProof.sign(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)), server.passFor(device.id)))

            val proven = "Proven(key=${device.id.value}, pass=Valid)"
            assertEquals(listOf(BOARD_PATH to proven, "/admin" to "WrongAudience", BOARD_PATH to proven), reads)
        }

    /**
     * Threads making one call's first read at the same instant all hear the one verdict. Ktor keeps a
     * call's attributes in a plain `HashMap`, so reads that did not take turns on it could each make
     * their own store of verdicts, and every one but the first to spend would hear `Replayed`.
     *
     * A probe, not a forced interleaving: the window is inside Ktor's own `computeIfAbsent`, where a
     * test has no hook. A barrier lines the threads up on each of [RACED_CALLS] calls instead.
     */
    @Test
    fun threadsMakingACallsFirstReadAtOnceAllHearOneVerdict() {
        // ALLOW-realDispatcher: the race is between real threads, so each read needs a thread of its own.
        Executors.newFixedThreadPool(RACING_READS).asCoroutineDispatcher().use { threads ->
            testApplication {
                val server = Server.create()
                val barrier = CyclicBarrier(RACING_READS)
                val readsByCall = mutableListOf<List<String>>()
                routing {
                    deviceProofNonce(server.gate)
                    get(BOARD_PATH) {
                        readsByCall += coroutineScope {
                            List(RACING_READS) {
                                async(threads) {
                                    barrier.await(5, TimeUnit.SECONDS)
                                    call.deviceProof(server.gate, server.wall).toString()
                                }
                            }.awaitAll()
                        }
                        call.respondText("ok")
                    }
                }
                val device = DeviceKey.generate()
                val pass = server.passFor(device.id)

                repeat(RACED_CALLS) {
                    client.get(boardUrl(DeviceProof.sign(device, AUDIENCE, BOARD_PATH, server.fetchNonce(client)), pass))
                }

                val agreed = List(RACING_READS) { "Proven(key=${device.id.value}, pass=Valid)" }
                val split = readsByCall.filter { it != agreed }
                assertAll(
                    { assertEquals(RACED_CALLS, readsByCall.size, "rig: every call was read by all the threads") },
                    { assertEquals(0, split.size, "calls whose reads disagreed, the first: ${split.firstOrNull()}") },
                )
            }
        }
    }

    /** [BOARD_PATH] with [proof] and [pass] in its query, as a dialer sends them. */
    private fun boardUrl(proof: DeviceProof, pass: Grant): String =
        listOf(PROOF_QUERY_PARAM to proof.wire, PASS_QUERY_PARAM to pass.wire)
            .joinToString("&", prefix = "$BOARD_PATH?") { (name, wire) -> "$name=${WIRE_BASE64.encode(wire).encodeURLParameter()}" }

    /**
     * A key store that, while [holding], stops [deviceKey] until [release]. The gate asks for its key to
     * judge a pass, which is after it has spent the proof's nonce.
     */
    private class HeldKeyStore(private val inner: InMemoryDeviceKeyStore) : DeviceKeyStore by inner {
        @Volatile
        var holding = false
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun deviceKey(): DeviceKey {
            if (holding) {
                reached.complete(Unit)
                release.await()
            }
            return inner.deviceKey()
        }
    }

    /** A server's gate over its own key store, revocations and nonces, on a test time source and a wall clock moved with it. */
    private class Server(
        val store: DeviceKeyStore,
        val revocations: RevocationList,
        val time: TestTimeSource,
        val wall: Clock,
        private val nonces: ProofNonces,
        private val audience: String,
    ) {
        val gate: DeviceProofGate = gateFor()

        /** A gate over this server's keys and nonces, for [room] and answering on [audience]. */
        fun gateFor(room: String = ROOM, audience: String = this.audience): DeviceProofGate =
            DeviceProofGate(store, revocations, PersonaCache.inMemory(bound = 1), setOf(audience), nonces, room)

        suspend fun passFor(device: DidKey): Grant =
            Grant.issue(store.deviceKey(), device, GrantScope.AnyRoomOfIssuer, issuedAt = NOW, notAfter = Grant.NO_EXPIRY)

        /** A device key store holding this server's pass. */
        suspend fun deviceHoldingAPass(): InMemoryDeviceKeyStore =
            InMemoryDeviceKeyStore().also { it.keepGrant(passFor(it.deviceKey().id)) }

        suspend fun fetchNonce(client: HttpClient): ByteArray = WIRE_BASE64.decode(client.get(KtorDeviceProof.NONCE_PATH).bodyAsText())

        companion object {
            suspend fun create(
                capacity: Int = ProofNonces.DEFAULT_CAPACITY,
                audience: String = AUDIENCE,
                store: DeviceKeyStore = InMemoryDeviceKeyStore(),
            ): Server {
                val time = TestTimeSource()
                val start = time.markNow()
                val wall = object : Clock {
                    override fun now(): Instant = Instant.fromEpochMilliseconds(NOW) + start.elapsedNow()
                }
                val revocations = RevocationList.inMemory()
                val nonces = ProofNonces.create(capacity = capacity, timeSource = time, clock = wall)
                return Server(store, revocations, time, wall, nonces, audience)
            }
        }
    }

    private suspend fun dialerFor(device: InMemoryDeviceKeyStore, server: Server, http: HttpClient) =
        DeviceProofDialer(device, server.store.deviceKey().id, ROOM) { server.fetchNonce(http) }

    private fun ApplicationTestBuilder.spoke(dispatcher: CoroutineDispatcher, weft: suspend () -> WebSocketDialContext) =
        KtorMeshClientLoom(
            httpClient = createClient { install(ClientWebSockets) },
            dispatcher = dispatcher,
            selfPeerId = CLIENT_ID,
            random = Random(42L),
            weft = weft,
        )

    /**
     * Dials [url] in the background, where no hub answers its Hello, and answers the principal
     * the accepted link carries: the extractor has run by the time [KtorConnectionSource.accept] returns.
     */
    private suspend fun acceptOne(scope: CoroutineScope, source: KtorConnectionSource, loom: KtorMeshClientLoom, url: String): Principal? {
        scope.launch { loom.weave(Rendezvous.Existing(advertisement(url))) }
        return (withTimeout(5_000) { source.accept() } as? PrincipalAttested)?.principal
    }

    private fun advertisement(url: String) = WebSocketAdvertisement(url = url, serverPeerId = HUB_ID, sessionName = "client")

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val RACING_READS = 8
        const val RACED_CALLS = 400
        const val ROOM = "board-1"
        const val AUDIENCE = "http://localhost"
        const val HUB_PATH = "/hub"
        const val HUB_URL = "ws://localhost$HUB_PATH"
        const val BOARD_PATH = "/board"
        const val ENCODED_PATH = "/board/caf%C3%A9"
        const val REFUSE_PATH = "/refuse"
        const val REFUSE_URL = "ws://localhost$REFUSE_PATH"
        const val ADMIT_PATH = "/admit"
        const val ADMIT_URL = "ws://localhost$ADMIT_PATH"
        val HUB_ID = PeerId("hub")
        val CLIENT_ID = PeerId("client")
    }
}

/**
 * The version-1 device proof [device] signs, as every build before protocol 17 wrote it for a device
 * dialling as itself, built here byte by byte: this build no longer writes version 1 (personas Task
 * 10.1). The layout is a `u16`-prefixed "kuilt/device-proof", version 1, then five `u16`-prefixed
 * fields: subject key, audience, resource, nonce, an empty channel binding; then the signature.
 */
@OptIn(IdentityInternalApi::class)
private suspend fun legacyV1DeviceProof(device: DeviceKey, audience: String, resource: String, nonce: ByteArray): ByteArray {
    fun u16(size: Int) = byteArrayOf((size ushr 8).toByte(), size.toByte())
    val tag = "kuilt/device-proof".encodeToByteArray()
    val fields = listOf(device.id.compressedPoint(), audience.encodeToByteArray(), resource.encodeToByteArray(), nonce, ByteArray(0))
    val layout = fields.fold(u16(tag.size) + tag + byteArrayOf(1)) { acc, field -> acc + u16(field.size) + field }
    return layout + device.sign(layout)
}
