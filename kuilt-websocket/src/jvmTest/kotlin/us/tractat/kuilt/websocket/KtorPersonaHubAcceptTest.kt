@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.encodeURLParameter
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalAttested
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantPresenter
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaGraph
import us.tractat.kuilt.identity.ProofNonces
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.incept
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PASS_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PROOF_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import us.tractat.kuilt.websocket.KtorServerLoom.Companion.DEFAULT_PING_PERIOD
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/**
 * A hub proving personas (personas Task 7.2, part one): [KtorConnectionSource]'s session-aware
 * constructor with the session-aware [KtorDeviceProof.principal], on `testApplication`, against a
 * hand-rolled persona dialer. The dialer is hand-rolled because the real one is part two: it signs
 * a version 2 [DeviceProof] naming the persona, upgrades with it, and sends the graph frame itself,
 * recording every frame it sent so each test can say what the hub was shown.
 */
class KtorPersonaHubAcceptTest {

    /**
     * End to end on a keyed hub: the persona device sends its graph, then speaks the mesh over the
     * same link. The hub's roster carries the persona with the key, and the keyed admission lets the
     * link in under its key's id. The handshake completing is the proof the accept read exactly one
     * frame: had it read the `MeshHello` too, or left the graph frame for the mesh, it would not.
     */
    @Test
    fun aPersonaDeviceWithItsGraphIsOnTheRosterAsPersonaAndKey() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val newcomers = mutableListOf<GrantPresenter>()
            val source = server.personaSource(this, HUB_PATH) { newcomers += it; false }
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val hub = hubMesh(HUB_ID, emptyList(), dispatcher, Random(1L), admission = LinkAdmission.keyed())
            val scope = CoroutineScope(currentCoroutineContext() + Job())
            scope.launch { hub.addLink(source.accept()) }
            val dialer = HandRolledDialer(wsClient())
            val spokeId = KeyedPeerId(phone.key.id, "tab-1").peerId
            val expected = HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona))

            try {
                val session = dialer.upgrade(server, phone.proof(server), pass = server.passFor(phone.key.id))
                val graphFrame = dialer.sendGraph(session, phone.graph.statements.map { it.wire })
                scope.async { peerMesh(spokeId, listOf(WebSocketConnection(session)), dispatcher, Random(7L)) }
                val roster = withTimeout(5_000) { hub.attestedPrincipals.first { spokeId in it } }
                assertAll(
                    { assertEquals(1, dialer.sent.size, "rig: the dialer sent one frame before the mesh's own") },
                    { assertContentEquals(graphFrame, dialer.sent.single(), "rig: that frame is the graph") },
                    { assertEquals(expected, roster[spokeId], "the principal is the persona with the key") },
                    { assertEquals(emptyList<GrantPresenter>(), newcomers, "a valid pass makes no newcomer") },
                )
            } finally {
                scope.cancel()
            }
        }

    /**
     * A device whose persona the hub holds sends an empty graph, and the hub's cache decides. The
     * control arm is the same empty frame to a hub that never heard of the persona: closed unproven,
     * so the attested arm rests on the cache, not on the empty list.
     */
    @Test
    fun anEmptyGraphIsJudgedOnTheHubsCache() =
        testApplication {
            val known = Server.create()
            val stranger = Server.create()
            val phone = Phone.create()
            known.personas.merge(phone.graph.persona, phone.graph.statements, presenterAdmitted = true)
            val knownSource = known.personaSource(this, KNOWN_PATH) { false }
            val strangerSource = stranger.personaSource(this, STRANGER_PATH) { false }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), knownSource, strangerSource)
            val dialer = HandRolledDialer(wsClient())

            try {
                val atKnown = dialer.upgrade(known, phone.proof(known, KNOWN_PATH), known.passFor(phone.key.id), KNOWN_PATH)
                dialer.sendGraph(atKnown, emptyList())
                val principal = accepted.principal()
                val atStranger = dialer.upgrade(stranger, phone.proof(stranger, STRANGER_PATH), stranger.passFor(phone.key.id), STRANGER_PATH)
                dialer.sendGraph(atStranger, emptyList())
                val closed = atStranger.closeCode()
                assertAll(
                    { assertContentEquals(byteArrayOf(0x80.toByte()), dialer.sent.first(), "rig: the frame was the empty graph") },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)), principal) },
                    { assertEquals(HubCloseCode.PersonaUnproven, closed, "control: a hub without the persona cannot prove it from nothing") },
                )
            } finally {
                accepted.close()
            }
        }

    /**
     * Mallory proves her own key, claims Ada's persona, and shows Ada's whole graph, which never
     * lists Mallory's key: closed unproven, and nothing is emitted. The next link the hub emits is
     * Ada's own, so a hub that emitted Mallory's link before closing it would fail on order.
     */
    @Test
    fun aKeyThePersonasGraphDoesNotHoldIsClosedUnproven() =
        testApplication {
            val server = Server.create()
            val ada = Phone.create()
            val mallory = Phone.create()
            val source = server.personaSource(this, HUB_PATH) { true }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), source)
            val dialer = HandRolledDialer(wsClient())

            try {
                val claim = DeviceProof.sign(mallory.key, AUDIENCE, HUB_PATH, server.nonce(), persona = ada.graph.persona)
                val malloryLink = dialer.upgrade(server, claim, pass = null)
                dialer.sendGraph(malloryLink, ada.graph.statements.map { it.wire })
                val closed = malloryLink.closeCode()
                val adaLink = dialer.upgrade(server, ada.proof(server), server.passFor(ada.key.id))
                dialer.sendGraph(adaLink, ada.graph.statements.map { it.wire })
                val first = accepted.principal()
                assertAll(
                    { assertEquals(HubCloseCode.PersonaUnproven, closed) },
                    {
                        assertEquals(
                            HubPrincipal.of(GrantPresenter.PersonaKey(ada.key.id, ada.graph.persona)),
                            first,
                            "the first link emitted is Ada's: Mallory's never was",
                        )
                    },
                )
            } finally {
                accepted.close()
            }
        }

    /** A persona device that sends nothing is closed once the hub's wait runs out; a device dialling as itself is never waited on. */
    @Test
    fun noGraphInTimeIsClosedAndADeviceIsNeverWaitedOn() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val device = server.deviceHoldingAPass()
            val source = server.personaSource(this, HUB_PATH, graphFrameTimeout = 200.milliseconds) { false }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), source)
            val dialer = HandRolledDialer(wsClient())

            try {
                val silent = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                val closed = silent.closeCode()
                val deviceKey = device.deviceKey()
                dialer.upgrade(server, DeviceProof.sign(deviceKey, AUDIENCE, HUB_PATH, server.nonce()), server.passFor(deviceKey.id))
                val devicePrincipal = accepted.principal()
                assertAll(
                    { assertEquals(emptyList<ByteArray>(), dialer.sent, "rig: neither link sent a frame") },
                    { assertEquals(HubCloseCode.GraphTimeout, closed) },
                    { assertEquals(Principal(deviceKey.id.value), devicePrincipal, "a device sends no frame and is attested") },
                )
            } finally {
                accepted.close()
            }
        }

    /**
     * The size checks. A frame past the bound, and statements past the gate's limit in a frame within
     * it, are closed too large before any statement is read. A frame whose statements come to exactly
     * the limit is judged, and closed unproven since they are junk: the bound left room for the
     * encoding, so the limit is the statements', not the frame's.
     */
    @Test
    fun theSizeChecksRefuseOnlyWhatIsReallyTooLarge() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val source = server.personaSource(this, HUB_PATH) { false }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), source)
            val dialer = HandRolledDialer(wsClient())
            suspend fun closedWith(frame: ByteArray): HubCloseCode? {
                val link = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                dialer.send(link, frame)
                return link.closeCode()
            }
            val max = DeviceProofGate.MAX_PRESENTED_BYTES

            try {
                val overBound = closedWith(ByteArray(PersonaGraphFrame.MAX_FRAME_BYTES + 1) { 0x80.toByte() })
                val overLimit = closedWith(PersonaGraphFrame.encode(listOf(ByteArray(max + 1))))
                val atLimit = closedWith(PersonaGraphFrame.encode(listOf(ByteArray(max - 1), ByteArray(1))))
                assertAll(
                    { assertEquals(3, dialer.sent.size, "rig: each link sent its frame") },
                    { assertEquals(HubCloseCode.GraphTooLarge, overBound, "a frame past the bound") },
                    { assertEquals(HubCloseCode.GraphTooLarge, overLimit, "statements past the gate's limit") },
                    { assertEquals(HubCloseCode.PersonaUnproven, atLimit, "statements at the limit are judged") },
                    { assertEquals(null, accepted.poll(), "no link was emitted") },
                )
            } finally {
                accepted.close()
            }
        }

    /** A first frame that is not a canonical graph frame closes the link, a mesh `MeshHello` and a text frame among them. */
    @Test
    fun aFirstFrameThatIsNotAGraphIsClosedMalformed() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val source = server.personaSource(this, HUB_PATH) { false }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), source)
            val dialer = HandRolledDialer(wsClient())
            suspend fun link() = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))

            try {
                val hello = link().also { dialer.send(it, byteArrayOf(0x01, 0x01, 0, 0, 0, 1, 0x41) + ByteArray(16)) }.closeCode()
                val trailing = link().also { dialer.send(it, PersonaGraphFrame.encode(emptyList()) + byteArrayOf(0)) }.closeCode()
                val text = link().also { it.send(Frame.Text("[]")) }.closeCode()
                assertAll(
                    { assertEquals(HubCloseCode.GraphMalformed, hello, "a MeshHello first") },
                    { assertEquals(HubCloseCode.GraphMalformed, trailing, "a byte after the array") },
                    { assertEquals(HubCloseCode.GraphMalformed, text, "a text frame") },
                    { assertEquals(null, accepted.poll(), "no link was emitted") },
                )
            } finally {
                accepted.close()
            }
        }

    /**
     * The clock is read again once the frame is in: a pass Valid at the upgrade and run out by the
     * time the graph arrives is judged run out, so the device is a newcomer. The rig holds the frame
     * back until the hub is waiting on it, which is after it checked the proof, and the control arm
     * sends the same frame without moving the clock.
     */
    @Test
    fun aPassThatRunsOutWhileTheHubWaitsIsJudgedRunOut() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val newcomers = mutableListOf<GrantPresenter>()
            val waiting = Channel<Unit>(Channel.UNLIMITED)
            val inner = KtorDeviceProof.principal(server.gate, { newcomers += it; false }, 30.seconds, server.wall)
            val source = KtorConnectionSource(application, HUB_PATH, DEFAULT_PING_PERIOD) { call, frame ->
                inner(call, HubFirstFrame { waiting.send(Unit); frame.read() })
            }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), source)
            val dialer = HandRolledDialer(wsClient())
            val expiring = Grant.issue(
                server.store.deviceKey(), phone.key.id, GrantScope.AnyRoomOfIssuer, issuedAt = NOW, notAfter = NOW + 1_000,
            )
            val persona = GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)
            suspend fun dial(moveClockBy: Duration): Principal? {
                val link = dialer.upgrade(server, phone.proof(server), expiring)
                withTimeout(5_000) { waiting.receive() }
                server.time += moveClockBy
                dialer.sendGraph(link, phone.graph.statements.map { it.wire })
                return accepted.principal()
            }

            try {
                val still = dial(Duration.ZERO)
                val askedBefore = newcomers.toList()
                val ranOut = dial(2.seconds)
                assertAll(
                    { assertEquals(HubPrincipal.of(persona), still, "control: the pass is valid when the clock stands") },
                    { assertEquals(emptyList<GrantPresenter>(), askedBefore, "control: nobody was a newcomer") },
                    { assertNull(ranOut, "a pass run out while the hub waited makes a newcomer, here refused") },
                    { assertEquals(listOf<GrantPresenter>(persona), newcomers, "the newcomer is asked about as the persona's device") },
                )
            } finally {
                accepted.close()
            }
        }

    /** A proven persona with no pass is a newcomer, asked about as the persona's device, and attested only when admitted. */
    @Test
    fun aPassLessPersonaIsANewcomerAskedAsThePersonasDevice() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val asked = mutableListOf<Pair<String, GrantPresenter>>()
            val refusing = server.personaSource(this, REFUSE_PATH) { asked += REFUSE_PATH to it; false }
            val admitting = server.personaSource(this, ADMIT_PATH) { asked += ADMIT_PATH to it; true }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), refusing, admitting)
            val dialer = HandRolledDialer(wsClient())
            val persona = GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)
            suspend fun dial(path: String): Principal? {
                val link = dialer.upgrade(server, phone.proof(server, path), pass = null, path = path)
                dialer.sendGraph(link, phone.graph.statements.map { it.wire })
                return accepted.principal()
            }

            try {
                val refused = dial(REFUSE_PATH)
                val admitted = dial(ADMIT_PATH)
                assertAll(
                    { assertNull(refused, "a refused newcomer is unattested") },
                    { assertEquals(HubPrincipal.of(persona), admitted, "an admitted newcomer is attested as the persona's device") },
                    { assertEquals(listOf<Pair<String, GrantPresenter>>(REFUSE_PATH to persona, ADMIT_PATH to persona), asked) },
                )
            } finally {
                accepted.close()
            }
        }

    /**
     * The request-only [KtorDeviceProof.principal] never attests a persona claim, not even as the bare
     * key, and does not ask its `newcomer` about it; it reads no frame, so the graph is left unread.
     * The control arm is a device dialling as itself, attested as before.
     */
    @Test
    fun theRequestOnlyPrincipalLeavesAPersonaClaimUnattested() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val device = server.deviceHoldingAPass()
            val asked = mutableListOf<Any>()
            val source = KtorConnectionSource(
                application,
                HUB_PATH,
                principalExtractor = KtorDeviceProof.principal(server.gate, { asked += it; true }, server.wall),
            )
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), source)
            val dialer = HandRolledDialer(wsClient())

            try {
                val asPersona = dialer.upgrade(server, phone.proof(server), pass = null)
                dialer.sendGraph(asPersona, phone.graph.statements.map { it.wire })
                val personaPrincipal = accepted.principal()
                val deviceKey = device.deviceKey()
                dialer.upgrade(server, DeviceProof.sign(deviceKey, AUDIENCE, HUB_PATH, server.nonce()), pass = null)
                val devicePrincipal = accepted.principal()
                assertAll(
                    { assertEquals(1, dialer.sent.size, "rig: the persona link sent its graph") },
                    { assertNull(personaPrincipal, "a persona claim is unattested on the request-only path") },
                    { assertEquals(Principal(deviceKey.id.value), devicePrincipal, "control: a device is attested") },
                    { assertEquals(listOf<Any>(deviceKey.id), asked, "only the device was asked about as a newcomer") },
                )
            } finally {
                accepted.close()
            }
        }

    /**
     * Pins today's limit, for the follow-up that lets a hub host as a persona: the gate checks a pass
     * as the hub's device key, so a pass issued in the hub's persona's name is not this hub's, and
     * its holder is a newcomer. When a hub hosts as a persona (#4148) this pass is valid, and this
     * test changes on purpose.
     */
    @Test
    fun aPassInAHubPersonasNameMakesANewcomerUntilAHubHostsAsAPersona() =
        testApplication {
            val server = Server.create()
            val hubPersonaKey = server.store.newPersonaKey()
            val hubPersona = incept(hubPersonaKey, recovery = emptyList(), random = Random(11L)).persona
            val device = DeviceKey.generate()
            val personaPass = Grant.issue(
                hubPersonaKey, GrantAuthority.Persona(hubPersona, hubPersonaKey.id), GrantSubject.Key(device.id),
                GrantScope.AnyRoomOfIssuer, issuedAt = NOW, notAfter = Grant.NO_EXPIRY,
            )
            val asked = mutableListOf<GrantPresenter>()
            val source = server.personaSource(this, HUB_PATH) { asked += it; false }
            val accepted = Accepted(CoroutineScope(currentCoroutineContext() + Job()), source)
            val dialer = HandRolledDialer(wsClient())

            try {
                dialer.upgrade(server, DeviceProof.sign(device, AUDIENCE, HUB_PATH, server.nonce()), personaPass)
                val principal = accepted.principal()
                dialer.upgrade(server, DeviceProof.sign(device, AUDIENCE, HUB_PATH, server.nonce()), server.passFor(device.id))
                val withHubKeysPass = accepted.principal()
                assertAll(
                    { assertNull(principal, "a pass in the hub persona's name is no pass here yet") },
                    { assertEquals(listOf<GrantPresenter>(GrantPresenter.Key(device.id)), asked, "its holder is a newcomer") },
                    { assertEquals(Principal(device.id.value), withHubKeysPass, "control: the hub key's own pass is valid") },
                )
            } finally {
                accepted.close()
            }
        }

    /** A persona: a device key in a fresh store, the graph that endorses it. */
    private class Phone(val key: PersonaDeviceKey, val graph: PersonaGraph) {
        suspend fun proof(server: Server, path: String = HUB_PATH): DeviceProof =
            DeviceProof.sign(key, AUDIENCE, path, server.nonce(), persona = graph.persona)

        companion object {
            suspend fun create(): Phone {
                val key = InMemoryDeviceKeyStore().newPersonaKey()
                return Phone(key, incept(key, recovery = emptyList(), random = Random(key.id.value.hashCode())))
            }
        }
    }

    /** A server's gate over its own key store, revocations, persona cache and nonces, on a test time source and a wall clock moved with it. */
    private class Server(
        val store: InMemoryDeviceKeyStore,
        val personas: PersonaCache,
        val time: TestTimeSource,
        val wall: Clock,
        val nonces: ProofNonces,
        val gate: DeviceProofGate,
    ) {
        suspend fun passFor(device: DidKey): Grant =
            Grant.issue(store.deviceKey(), device, GrantScope.AnyRoomOfIssuer, issuedAt = NOW, notAfter = Grant.NO_EXPIRY)

        suspend fun deviceHoldingAPass(): InMemoryDeviceKeyStore =
            InMemoryDeviceKeyStore().also { it.keepGrant(passFor(it.deviceKey().id)) }

        suspend fun nonce(): ByteArray = gate.issueNonce()

        fun personaSource(
            app: ApplicationTestBuilder,
            path: String,
            graphFrameTimeout: Duration = 30.seconds,
            newcomer: suspend (GrantPresenter) -> Boolean,
        ): KtorConnectionSource = KtorConnectionSource(
            app.application,
            path,
            DEFAULT_PING_PERIOD,
            KtorDeviceProof.principal(gate, newcomer, graphFrameTimeout, wall),
        )

        companion object {
            suspend fun create(): Server {
                val time = TestTimeSource()
                val start = time.markNow()
                val wall = object : Clock {
                    override fun now(): Instant = Instant.fromEpochMilliseconds(NOW) + start.elapsedNow()
                }
                val store = InMemoryDeviceKeyStore()
                val personas = PersonaCache.inMemory(bound = 8)
                val nonces = ProofNonces.create(timeSource = time, clock = wall)
                val gate = DeviceProofGate(store, RevocationList.inMemory(), personas, setOf(AUDIENCE), nonces, ROOM)
                return Server(store, personas, time, wall, nonces, gate)
            }
        }
    }

    /**
     * A persona dialer written out by hand: it upgrades with a proof and a pass in the query, and
     * sends whatever frames a test hands it, recording each.
     */
    private class HandRolledDialer(private val http: HttpClient) {
        val sent = mutableListOf<ByteArray>()

        suspend fun upgrade(server: Server, proof: DeviceProof, pass: Grant?, path: String = HUB_PATH): DefaultClientWebSocketSession {
            val query = listOfNotNull(
                PROOF_QUERY_PARAM to WIRE_BASE64.encode(proof.wire),
                pass?.let { PASS_QUERY_PARAM to WIRE_BASE64.encode(it.wire) },
            ).joinToString("&") { (name, value) -> "$name=${value.encodeURLParameter()}" }
            return http.webSocketSession("ws://localhost$path?$query")
        }

        suspend fun sendGraph(session: DefaultClientWebSocketSession, wires: List<ByteArray>): ByteArray =
            PersonaGraphFrame.encode(wires).also { send(session, it) }

        suspend fun send(session: DefaultClientWebSocketSession, frame: ByteArray) {
            session.send(Frame.Binary(fin = true, data = frame))
            sent += frame
        }
    }

    /** Every link the sources emit, in order, read off by a pump per source. */
    private class Accepted(private val scope: CoroutineScope, vararg sources: KtorConnectionSource) {
        private val links = Channel<Connection>(Channel.UNLIMITED)

        init {
            sources.forEach { source -> scope.launch { while (true) links.send(source.accept()) } }
        }

        /** The next emitted link's principal, waiting for it. */
        suspend fun principal(): Principal? = (withTimeout(5_000) { links.receive() } as? PrincipalAttested)?.principal

        /** A link emitted already, or `null`. */
        fun poll(): Connection? = links.tryReceive().getOrNull()

        fun close() = scope.cancel()
    }

    private fun ApplicationTestBuilder.wsClient(): HttpClient = createClient { install(ClientWebSockets) }

    private suspend fun DefaultClientWebSocketSession.closeCode(): HubCloseCode? =
        withTimeout(5_000) { closeReason.await() }?.code?.let(HubCloseCode::fromCode)

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val ROOM = "board-1"
        const val AUDIENCE = "http://localhost"
        const val HUB_PATH = "/hub"
        const val KNOWN_PATH = "/known"
        const val STRANGER_PATH = "/stranger"
        const val REFUSE_PATH = "/refuse"
        const val ADMIT_PATH = "/admit"
        val HUB_ID = PeerId("hub")
    }
}
