@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.request.path
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalAttested
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.identity.DeviceProofVerdict
import us.tractat.kuilt.identity.DeviceRank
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
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.ProofNonces
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.endorse
import us.tractat.kuilt.identity.incept
import us.tractat.kuilt.identity.merge
import us.tractat.kuilt.identity.revoke
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.closingAll
import us.tractat.kuilt.test.withoutJobOrHandler
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PASS_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PROOF_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import us.tractat.kuilt.websocket.KtorServerLoom.Companion.DEFAULT_PING_PERIOD
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
     * frame: had it read the Hello too, or left the graph frame for the mesh, it would not.
     */
    @Test
    fun aPersonaDeviceWithItsGraphIsOnTheRosterAsPersonaAndKey() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val newcomers = mutableListOf<GrantPresenter>()
            val source = server.personaSource(this, HUB_PATH) { newcomers += it; false }
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val hub = hubMesh(LinkMemory(HUB_ID), emptyList(), dispatcher, Random(1L), admission = LinkAdmission.keyed())
            val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            scope.launch { hub.addLink(source.accept()) }
            val dialer = HandRolledDialer(wsClient())
            val spokeId = KeyedPeerId(phone.key.id, "tab-1").peerId
            val expected = HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona))

            closingAll(scope) {
                val session = dialer.upgrade(server, phone.proof(server), pass = server.passFor(phone.key.id))
                val graphFrame = dialer.sendGraph(session, phone.graph.statements.map { it.wire })
                scope.async { peerMesh(LinkMemory(spokeId), listOf(WebSocketConnection(session)), dispatcher, Random(7L)) }
                val roster = withTimeout(5_000) { hub.attestedPrincipals.first { spokeId in it } }
                assertAll(
                    { assertEquals(1, dialer.sent.size, "rig: the dialer sent one frame before the mesh's own") },
                    { assertContentEquals(graphFrame, dialer.sent.single(), "rig: that frame is the graph") },
                    { assertEquals(expected, roster[spokeId], "the principal is the persona with the key") },
                    { assertEquals(emptyList<GrantPresenter>(), newcomers, "a valid pass makes no newcomer") },
                )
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
            known.personas.merge(phone.graph.persona, phone.graph.statements, presenterAdmitted = true, now = 0)
            val knownSource = known.personaSource(this, KNOWN_PATH) { false }
            val strangerSource = stranger.personaSource(this, STRANGER_PATH) { false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), knownSource, strangerSource)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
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
            }
        }

    /**
     * Mallory proves her own key, claims Ada's persona, and shows Ada's whole graph, which never
     * lists Mallory's key: closed unproven, and nothing is emitted. The next link the hub emits is
     * Ada's own, so a hub that emitted Mallory's link before closing it would fail on order. The
     * hub's `newcomer` admits anyone and is never asked, since a newcomer is asked about only once
     * its persona is proven, and Ada holds a pass.
     */
    @Test
    fun aKeyThePersonasGraphDoesNotHoldIsClosedUnproven() =
        testApplication {
            val server = Server.create()
            val ada = Phone.create()
            val mallory = Phone.create()
            val asked = mutableListOf<GrantPresenter>()
            val source = server.personaSource(this, HUB_PATH) { asked += it; true }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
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
                    { assertEquals(emptyList<GrantPresenter>(), asked, "nobody was asked about: Mallory's claim was never proven") },
                )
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
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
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
            }
        }

    /**
     * The size checks within the frame bound; Ktor's own limit refuses a frame past it
     * ([ktorRefusesAFramePastTheBoundAndAnAttestedLinkCarriesALargeFrame]). Statements past the gate's
     * limit in a frame within the bound are closed too large before any statement is read. A frame whose statements come to exactly
     * the limit is judged, and closed unproven since they are junk: the bound left room for the
     * encoding, so the limit is the statements', not the frame's.
     */
    @Test
    fun theSizeChecksRefuseOnlyWhatIsReallyTooLarge() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val source = server.personaSource(this, HUB_PATH) { false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())
            suspend fun closedWith(frame: ByteArray): HubCloseCode? {
                val link = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                dialer.send(link, frame)
                return link.closeCode()
            }
            val max = DeviceProofGate.MAX_PRESENTED_BYTES

            closingAll(accepted.scope) {
                val overLimit = closedWith(PersonaGraphFrame.encode(listOf(ByteArray(max + 1))))
                val atLimit = closedWith(PersonaGraphFrame.encode(listOf(ByteArray(max - 1), ByteArray(1))))
                assertAll(
                    { assertEquals(2, dialer.sent.size, "rig: each link sent its frame") },
                    { assertEquals(HubCloseCode.GraphTooLarge, overLimit, "statements past the gate's limit") },
                    { assertEquals(HubCloseCode.PersonaUnproven, atLimit, "statements at the limit are judged") },
                    { assertEquals(null, accepted.poll(), "no link was emitted") },
                )
            }
        }

    /** A first frame that is not a canonical graph frame closes the link, a mesh Hello and a text frame among them. */
    @Test
    fun aFirstFrameThatIsNotAGraphIsClosedMalformed() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val source = server.personaSource(this, HUB_PATH) { false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())
            suspend fun link() = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))

            closingAll(accepted.scope) {
                val hello = link().also { dialer.send(it, byteArrayOf(0x01, 0x01, 0, 0, 0, 1, 0x41) + ByteArray(16)) }.closeCode()
                val trailing = link().also { dialer.send(it, PersonaGraphFrame.encode(emptyList()) + byteArrayOf(0)) }.closeCode()
                val text = link().also { it.send(Frame.Text("[]")) }.closeCode()
                assertAll(
                    { assertEquals(HubCloseCode.GraphMalformed, hello, "a Hello first") },
                    { assertEquals(HubCloseCode.GraphMalformed, trailing, "a byte after the array") },
                    { assertEquals(HubCloseCode.GraphMalformed, text, "a text frame") },
                    { assertEquals(null, accepted.poll(), "no link was emitted") },
                )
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
            val inner = KtorDeviceProof.principal(server.gate, { newcomers += it; false }, 30.seconds, server.judgements, server.wall)
            val source = KtorConnectionSource(application, HUB_PATH, DEFAULT_PING_PERIOD) { call, frame ->
                inner(call, HubFirstFrame { waiting.send(Unit); frame.read() })
            }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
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

            closingAll(accepted.scope) {
                val still = dial(Duration.ZERO)
                val askedBefore = newcomers.toList()
                val ranOut = dial(2.seconds)
                assertAll(
                    { assertEquals(HubPrincipal.of(persona), still, "control: the pass is valid when the clock stands") },
                    { assertEquals(emptyList<GrantPresenter>(), askedBefore, "control: nobody was a newcomer") },
                    { assertNull(ranOut, "a pass run out while the hub waited makes a newcomer, here refused") },
                    { assertEquals(listOf<GrantPresenter>(persona), newcomers, "the newcomer is asked about as the persona's device") },
                )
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
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), refusing, admitting)
            val dialer = HandRolledDialer(wsClient())
            val persona = GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)
            suspend fun dial(path: String): Principal? {
                val link = dialer.upgrade(server, phone.proof(server, path), pass = null, path = path)
                dialer.sendGraph(link, phone.graph.statements.map { it.wire })
                return accepted.principal()
            }

            closingAll(accepted.scope) {
                val refused = dial(REFUSE_PATH)
                val admitted = dial(ADMIT_PATH)
                assertAll(
                    { assertNull(refused, "a refused newcomer is unattested") },
                    { assertEquals(HubPrincipal.of(persona), admitted, "an admitted newcomer is attested as the persona's device") },
                    { assertEquals(listOf<Pair<String, GrantPresenter>>(REFUSE_PATH to persona, ADMIT_PATH to persona), asked) },
                )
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
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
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
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
                dialer.upgrade(server, DeviceProof.sign(device, AUDIENCE, HUB_PATH, server.nonce()), personaPass)
                val principal = accepted.principal()
                dialer.upgrade(server, DeviceProof.sign(device, AUDIENCE, HUB_PATH, server.nonce()), server.passFor(device.id))
                val withHubKeysPass = accepted.principal()
                assertAll(
                    { assertNull(principal, "a pass in the hub persona's name is no pass here yet") },
                    { assertEquals(listOf<GrantPresenter>(GrantPresenter.Key(device.id)), asked, "its holder is a newcomer") },
                    { assertEquals(Principal(device.id.value), withHubKeysPass, "control: the hub key's own pass is valid") },
                )
            }
        }

    /**
     * A proof that names a persona and is refused, here over a nonce already spent, closes the link
     * unproven: the dialer learns its persona was not proven, rather than meeting a mesh-level drop
     * when the hub hands its graph frame to the mesh. The hub reads no frame to decide it. The control
     * arm is a device proof refused the same way, which is unattested, as before personas.
     */
    @Test
    fun aRefusedPersonaProofIsClosedUnprovenAndARefusedDeviceProofIsUnattested() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val device = server.deviceHoldingAPass().deviceKey()
            val source = server.personaSource(this, HUB_PATH) { false }
            val deviceSource = server.personaSource(this, DEVICE_PATH) { false }
            val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val accepted = Accepted(scope, source)
            val devicesAccepted = Accepted(scope, deviceSource)
            val dialer = HandRolledDialer(wsClient())
            val graph = phone.graph.statements.map { it.wire }
            val persona = HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona))

            closingAll(scope) {
                val personaProof = phone.proof(server)
                dialer.upgrade(server, personaProof, server.passFor(phone.key.id)).also { dialer.sendGraph(it, graph) }
                val first = accepted.principal()
                val replayed = dialer.upgrade(server, personaProof, server.passFor(phone.key.id))
                dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id)).also { dialer.sendGraph(it, graph) }
                val next = accepted.principal()
                val closed = replayed.closeCodeWithin(2.seconds)
                val deviceProof = DeviceProof.sign(device, AUDIENCE, DEVICE_PATH, server.nonce())
                dialer.upgrade(server, deviceProof, server.passFor(device.id), DEVICE_PATH)
                val deviceFirst = devicesAccepted.principal()
                dialer.upgrade(server, deviceProof, server.passFor(device.id), DEVICE_PATH)
                val deviceReplayed = devicesAccepted.principal()
                assertAll(
                    { assertEquals(persona, first, "rig: the proof was good the first time") },
                    { assertEquals(HubCloseCode.PersonaUnproven, closed, "the replayed persona proof is closed unproven") },
                    { assertEquals(persona, next, "the next link emitted is the fresh one: the replayed one never was") },
                    { assertEquals(Principal(device.id.value), deviceFirst, "control rig: the device proof was good the first time") },
                    { assertNull(deviceReplayed, "a replayed device proof is unattested, as before") },
                )
            }
        }

    /**
     * An app's own gate reads the proof before the upgrade, and the hub reads it again to attest the
     * link's persona (#4223). The persona is judged on the frame the link sends, after both reads, so
     * the second arm, whose graph is not the persona it claims, is refused though its proof was good.
     */
    @Test
    fun anAppsGateAndTheHubBothReadOnePersonaProof() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val stranger = Phone.create()
            val gateRead = mutableListOf<DeviceProofVerdict?>()
            application.intercept(ApplicationCallPipeline.Plugins) {
                if (context.request.path() == HUB_PATH) gateRead += context.deviceProof(server.gate, server.wall)
            }
            val source = server.personaSource(this, HUB_PATH) { false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
                val unproven = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                dialer.sendGraph(unproven, stranger.graph.statements.map { it.wire })
                val refused = unproven.closeCode()
                val link = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                dialer.sendGraph(link, phone.graph.statements.map { it.wire })
                val attested = accepted.scope.async { accepted.principal() }
                // A hub that hears a replay closes the link, so take whichever comes first.
                val principal = select<Any?> {
                    attested.onAwait { it }
                    link.closeReason.onAwait { "closed: $it" }
                }
                assertAll(
                    { assertEquals(2, gateRead.count { it is DeviceProofVerdict.Proven }, "rig: the app's gate read each proof first, as proven") },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)), principal, "the hub attests the persona") },
                    { assertEquals(HubCloseCode.PersonaUnproven, refused, "and still judges the graph each link sends") },
                )
            }
        }

    /**
     * Ktor itself refuses a graph frame one byte past the bound, before any of it is buffered: the
     * hub lowers the session's own frame limit while it decides the link. A frame of exactly the
     * bound reaches the hub's checks, and is closed malformed since it is junk. Once the link is
     * attested the limit is the host's again, and the link carries a frame four times the bound.
     */
    @Test
    fun ktorRefusesAFramePastTheBoundAndAnAttestedLinkCarriesALargeFrame() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val source = server.personaSource(this, HUB_PATH) { false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())
            suspend fun link() = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
            val bound = PersonaGraphFrame.MAX_FRAME_BYTES

            closingAll(accepted.scope) {
                val overBound = link().also { dialer.send(it, ByteArray(bound + 1) { 0x80.toByte() }) }.rawCloseCode()
                val atBound = link().also { dialer.send(it, ByteArray(bound) { 0x80.toByte() }) }.rawCloseCode()
                val attested = link().also { dialer.sendGraph(it, phone.graph.statements.map { statement -> statement.wire }) }
                val hubSide = accepted.next()
                val large = ByteArray(4 * bound) { it.toByte() }
                dialer.send(attested, large)
                val received = withTimeout(5_000) { hubSide.incoming.first() }
                assertAll(
                    { assertEquals(CloseReason.Codes.TOO_BIG.code, overBound, "Ktor's own limit refused the frame") },
                    { assertEquals(HubCloseCode.GraphMalformed.code, atBound, "a frame at the bound is read and judged") },
                    {
                        assertEquals(
                            HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)),
                            (hubSide as? PrincipalAttested)?.principal,
                            "rig: the large frame rides an attested link",
                        )
                    },
                    { assertContentEquals(large, received, "the attested link carries a frame past the graph bound") },
                )
            }
        }

    /**
     * Pins what makes a persona dialer safe against a hub from before personas (risk 13). Such a hub
     * attests the bare key and hands the graph frame to the mesh, which refuses its lead byte as no
     * frame type, so the link drops before the Hello behind it is read and the spoke never
     * reaches the roster. The control arm is the same old hub and the same proof with no graph
     * frame: admitted, so the drop is the graph frame's doing.
     */
    @Test
    fun anOldHubNeverAttestsAPersonaDialerThatSendsItsGraph() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val oldExtractor: suspend (ApplicationCall) -> Principal? = { call ->
                (call.deviceProof(server.gate, server.wall) as? DeviceProofVerdict.Proven)?.let { Principal(it.key.value) }
            }
            val oldSource = KtorConnectionSource(application, OLD_PATH, principalExtractor = oldExtractor)
            val controlSource = KtorConnectionSource(application, CONTROL_PATH, principalExtractor = oldExtractor)
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val oldHub = hubMesh(LinkMemory(HUB_ID), emptyList(), dispatcher, Random(1L), admission = LinkAdmission.keyed())
            val controlHub = hubMesh(LinkMemory(HUB_ID), emptyList(), dispatcher, Random(2L), admission = LinkAdmission.keyed())
            // A supervisor: the old arm's spoke fails when its link drops, and must not take the control arm down with it.
            val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val oldLink = scope.async { oldHub.addLink(oldSource.accept()) }
            scope.launch { controlHub.addLink(controlSource.accept()) }
            val dialer = HandRolledDialer(wsClient())
            val spokeId = KeyedPeerId(phone.key.id, "tab-1").peerId

            closingAll(scope) {
                val atOld = dialer.upgrade(server, phone.proof(server, OLD_PATH), server.passFor(phone.key.id), OLD_PATH)
                dialer.sendGraph(atOld, phone.graph.statements.map { it.wire })
                scope.async { peerMesh(LinkMemory(spokeId), listOf(WebSocketConnection(atOld)), dispatcher, Random(7L)) }
                val refused = withTimeout(5_000) { assertFailsWith<IllegalArgumentException> { oldLink.await() } }
                val atControl = dialer.upgrade(server, phone.proof(server, CONTROL_PATH), server.passFor(phone.key.id), CONTROL_PATH)
                scope.async { peerMesh(LinkMemory(spokeId), listOf(WebSocketConnection(atControl)), dispatcher, Random(8L)) }
                val controlRoster = withTimeout(5_000) { controlHub.attestedPrincipals.first { spokeId in it } }
                assertAll(
                    { assertEquals(1, dialer.sent.size, "rig: the old hub was sent the graph frame") },
                    {
                        assertEquals(
                            "Hello preamble does not start with the kuilt magic",
                            refused.message.orEmpty().substringBefore(" 6b"),
                            "the hub's mesh refused the graph frame, which is no Hello",
                        )
                    },
                    { assertNull(oldHub.attestedPrincipals.value[spokeId], "the old hub never attested the persona dialer") },
                    { assertEquals(Principal(phone.key.id.value), controlRoster[spokeId], "control: with no graph frame it is admitted") },
                )
            }
        }

    /**
     * A pass to a persona is valid on this hub only through the persona verdict. The same device,
     * holding a pass issued to its persona, is a newcomer dialling as itself, and known dialling as
     * the persona's device.
     */
    @Test
    fun aPassToAPersonaIsValidOnlyThroughThePersonaVerdict() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            server.personas.merge(phone.graph.persona, phone.graph.statements, presenterAdmitted = true, now = 0)
            val hubKey = server.store.deviceKey()
            val personaPass = Grant.issue(
                hubKey, GrantAuthority.Key(hubKey.id), GrantSubject.Persona(phone.graph.persona),
                GrantScope.AnyRoomOfIssuer, issuedAt = NOW, notAfter = Grant.NO_EXPIRY,
            )
            val asked = mutableListOf<GrantPresenter>()
            val source = server.personaSource(this, HUB_PATH) { asked += it; false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
                dialer.upgrade(server, DeviceProof.sign(phone.key, AUDIENCE, HUB_PATH, server.nonce()), personaPass)
                val asItself = accepted.principal()
                dialer.upgrade(server, phone.proof(server), personaPass).also { dialer.sendGraph(it, emptyList()) }
                val asPersona = accepted.principal()
                assertAll(
                    { assertNull(asItself, "dialling as itself, a pass to its persona is no pass") },
                    { assertEquals(listOf<GrantPresenter>(GrantPresenter.Key(phone.key.id)), asked, "a newcomer as itself, and only then") },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)), asPersona) },
                )
            }
        }

    /**
     * A revocation the hub hears while it waits for the graph frame refuses the device, though the
     * graph the device then sends leaves the revocation out: the hub judges on its own cache with
     * the frame merged in. The control arm is the same dial with no revocation: attested.
     */
    @Test
    fun aRevocationThatLandsDuringTheWaitStillRefuses() =
        testApplication {
            val server = Server.create()
            val owner = InMemoryDeviceKeyStore().newPersonaKey()
            val phoneKey = InMemoryDeviceKeyStore().newPersonaKey()
            val incepted = incept(owner, recovery = emptyList(), random = Random(3L))
            val endorsement = assertIs<PersonaWrite.Written<*>>(incepted.endorse(owner, phoneKey.id, phoneKey.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
            val graph = incepted.merge(listOf(endorsement.statement), server.store.keyScheme).graph
            server.personas.merge(graph.persona, graph.statements, presenterAdmitted = true, now = 0)
            val revocation = assertIs<PersonaWrite.Written<*>>(graph.revoke(owner, phoneKey.id)).statement
            val waiting = Channel<Unit>(Channel.UNLIMITED)
            val inner = KtorDeviceProof.principal(server.gate, { false }, 30.seconds, server.judgements, server.wall)
            val source = KtorConnectionSource(application, HUB_PATH, DEFAULT_PING_PERIOD) { call, frame ->
                inner(call, HubFirstFrame { waiting.send(Unit); frame.read() })
            }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())
            suspend fun dial(): DefaultClientWebSocketSession {
                val proof = DeviceProof.sign(phoneKey, AUDIENCE, HUB_PATH, server.nonce(), persona = graph.persona)
                val link = dialer.upgrade(server, proof, server.passFor(phoneKey.id))
                withTimeout(5_000) { waiting.receive() }
                return link
            }

            closingAll(accepted.scope) {
                dialer.sendGraph(dial(), graph.statements.map { it.wire })
                val control = accepted.principal()
                val revoked = dial()
                server.personas.merge(graph.persona, listOf(revocation), presenterAdmitted = true, now = 0)
                dialer.sendGraph(revoked, graph.statements.map { it.wire })
                val closed = revoked.closeCode()
                val sentWires = PersonaGraphFrame.decode(dialer.sent.last()).orEmpty()
                assertAll(
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(phoneKey.id, graph.persona)), control, "control: attested") },
                    { assertTrue(sentWires.none { it.contentEquals(revocation.wire) }, "rig: the graph sent leaves the revocation out") },
                    { assertEquals(HubCloseCode.PersonaUnproven, closed, "the revocation heard during the wait refuses") },
                )
            }
        }

    /**
     * A link cancelled while the hub waits for its graph frame, here by cancelling the session's
     * handler, closes and is never emitted. Real time: `testApplication` runs its engine on its own
     * dispatchers, which a test scheduler does not drive, so the rig waits on the hub's signal
     * rather than on a clock.
     */
    @Test
    fun aCancelDuringTheWaitClosesTheLinkAndEmitsNothing() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val handlers = Channel<Job>(Channel.UNLIMITED)
            val inner = KtorDeviceProof.principal(server.gate, { false }, 30.seconds, server.judgements, server.wall)
            val source = KtorConnectionSource(application, HUB_PATH, DEFAULT_PING_PERIOD) { call, frame ->
                inner(call, HubFirstFrame { handlers.send(currentCoroutineContext().job); frame.read() })
            }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())

            closingAll(accepted.scope) {
                val link = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                val handler = withTimeout(5_000) { handlers.receive() }
                handler.cancel()
                withTimeout(5_000) { link.closeReason.await() }
                val after = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                dialer.sendGraph(after, phone.graph.statements.map { it.wire })
                val next = accepted.principal()
                assertAll(
                    { assertTrue(handler.isCancelled, "rig: the handler was cancelled while it waited") },
                    {
                        assertEquals(
                            HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)),
                            next,
                            "the first link emitted is the next one: the cancelled one never was",
                        )
                    },
                )
            }
        }

    /**
     * A bound of two judgements, both held here as two already running: the next persona link's
     * graph waits for a permit, neither emitted nor closed meanwhile, and is attested once one is
     * given back. The wait counts against `graphFrameTimeout`: the same wait on a source whose
     * timeout runs out first closes the link `Busy` though its frame came, since the hub judged
     * nothing of the device, and gives back no permit it never took.
     */
    @Test
    fun aPersonaLinkWaitsForAJudgementPermitWithinItsTimeout() =
        testApplication {
            val server = Server.create()
            val phone = Phone.create()
            val permits = WatchedSemaphore(2)
            val source = server.personaSource(this, HUB_PATH, judgements = permits) { false }
            val timed = server.personaSource(this, TIMED_PATH, graphFrameTimeout = 300.milliseconds, judgements = permits) { false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source, timed)
            val dialer = HandRolledDialer(wsClient())
            val graph = phone.graph.statements.map { it.wire }

            closingAll(accepted.scope) {
                val held = List(2) { permits.tryAcquire() }
                val link = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                dialer.sendGraph(link, graph)
                val askedForAPermit = withTimeoutOrNull(5_000) { permits.acquiring.receive() }
                val emittedWhileWaiting = accepted.poll()
                val openWhileWaiting = !link.closeReason.isCompleted
                permits.release()
                // A link emitted while it should have waited is the one to judge; reading another would only time out.
                val principal = emittedWhileWaiting?.let { (it as? PrincipalAttested)?.principal } ?: accepted.principal()
                val heldAgain = permits.tryAcquire()
                val late = dialer.upgrade(server, phone.proof(server, TIMED_PATH), server.passFor(phone.key.id), TIMED_PATH)
                dialer.sendGraph(late, graph)
                val lateAsked = withTimeoutOrNull(5_000) { permits.acquiring.receive() }
                val closed = late.closeCodeWithin(5.seconds)
                repeat(2) { permits.release() }
                assertAll(
                    { assertEquals(listOf(true, true, true), held + heldAgain, "rig: the test held both permits each time") },
                    { assertEquals(Unit, askedForAPermit, "rig: the link asked for a permit") },
                    { assertNull(emittedWhileWaiting, "a link waiting for a permit is not emitted") },
                    { assertTrue(openWhileWaiting, "nor closed") },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)), principal) },
                    { assertEquals(Unit, lateAsked, "rig: the late link's frame came and it asked for a permit") },
                    { assertEquals(HubCloseCode.Busy, closed, "the permit wait counts against graphFrameTimeout, and says to back off") },
                    { assertEquals(2, permits.availablePermits, "no permit leaked or given back twice") },
                )
            }
        }

    /**
     * A hub holding as many spent nonces as it can refuses to spend another (`Overloaded`). A persona
     * proof refused that way is closed `Busy`, not `PersonaUnproven`: nothing about the device was
     * judged, and the dialer should back off rather than give up on the persona. The control arm is a
     * device proof refused the same way on the same hub, which stays unattested, as part one left it.
     */
    @Test
    fun anOverloadedHubClosesAPersonaProofBusy() =
        testApplication {
            val server = Server.create(nonceCapacity = 1)
            val phone = Phone.create()
            val device = server.deviceHoldingAPass()
            val source = server.personaSource(this, HUB_PATH) { false }
            val accepted = Accepted(RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler()), source)
            val dialer = HandRolledDialer(wsClient())
            val graph = phone.graph.statements.map { it.wire }

            closingAll(accepted.scope) {
                val first = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                dialer.sendGraph(first, graph)
                val spentTheOnlySlot = accepted.principal()
                val second = dialer.upgrade(server, phone.proof(server), server.passFor(phone.key.id))
                val closed = second.closeCode()
                val deviceProof = DeviceProof.sign(device.deviceKey(), AUDIENCE, HUB_PATH, server.nonce())
                dialer.upgrade(server, deviceProof, server.passFor(device.deviceKey().id))
                val deviceLink = accepted.next()
                val verdict = server.gate.verify(phone.proof(server).wire, null, HUB_PATH, NOW)
                assertAll(
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(phone.key.id, phone.graph.persona)), spentTheOnlySlot, "rig: the first proof spent the only slot") },
                    { assertEquals(DeviceProofVerdict.Overloaded, verdict, "rig: the hub now refuses every proof as overloaded") },
                    { assertEquals(HubCloseCode.Busy, closed, "an overloaded persona proof says to back off") },
                    { assertNull((deviceLink as? PrincipalAttested)?.principal, "control: an overloaded device proof stays unattested") },
                )
            }
        }

    /** `graphFrameTimeout` is positive and finite, or there is no accept: an infinite wait is the one it exists to rule out. */
    @Test
    fun graphFrameTimeoutMustBePositiveAndFinite() =
        testApplication {
            val server = Server.create()
            val refused = listOf(Duration.ZERO, (-1).seconds, Duration.INFINITE).map { timeout ->
                timeout to runCatchingIllegal { KtorDeviceProof.principal(server.gate, { false }, timeout, server.judgements) }
            }
            val control = runCatchingIllegal { KtorDeviceProof.principal(server.gate, { false }, 1.milliseconds, server.judgements) }
            assertAll(
                *refused.map { (timeout, failure) -> { assertNotNull(failure, "$timeout is refused"); Unit } }.toTypedArray(),
                { assertNull(control, "control: a millisecond is a timeout") },
            )
        }

    /** What [block] threw as an [IllegalArgumentException], or `null` when it returned. Nothing in it suspends. */
    private inline fun runCatchingIllegal(block: () -> Unit): IllegalArgumentException? =
        try {
            block()
            null
        } catch (failure: IllegalArgumentException) {
            failure
        }

    /** A [Semaphore] that says each time a link asks it for a permit, before it waits for one. */
    private class WatchedSemaphore(permits: Int, private val inner: Semaphore = Semaphore(permits)) : Semaphore by inner {
        val acquiring = Channel<Unit>(Channel.UNLIMITED)

        override suspend fun acquire() {
            acquiring.send(Unit)
            inner.acquire()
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
        /** How many persona claims this server judges at once, shared by every source it mounts. */
        val judgements: Semaphore = Semaphore(JUDGEMENTS)

        suspend fun passFor(device: DidKey): Grant =
            Grant.issue(store.deviceKey(), device, GrantScope.AnyRoomOfIssuer, issuedAt = NOW, notAfter = Grant.NO_EXPIRY)

        suspend fun deviceHoldingAPass(): InMemoryDeviceKeyStore =
            InMemoryDeviceKeyStore().also { it.keepGrant(passFor(it.deviceKey().id)) }

        suspend fun nonce(): ByteArray = gate.issueNonce()

        fun personaSource(
            app: ApplicationTestBuilder,
            path: String,
            graphFrameTimeout: Duration = 30.seconds,
            judgements: Semaphore = this.judgements,
            newcomer: suspend (GrantPresenter) -> Boolean,
        ): KtorConnectionSource = KtorConnectionSource(
            app.application,
            path,
            DEFAULT_PING_PERIOD,
            KtorDeviceProof.principal(gate, newcomer, graphFrameTimeout, judgements, wall),
        )

        companion object {
            suspend fun create(nonceCapacity: Int = ProofNonces.DEFAULT_CAPACITY): Server {
                val time = TestTimeSource()
                val start = time.markNow()
                val wall = object : Clock {
                    override fun now(): Instant = Instant.fromEpochMilliseconds(NOW) + start.elapsedNow()
                }
                val store = InMemoryDeviceKeyStore()
                val personas = PersonaCache.inMemory(bound = 8)
                val nonces = ProofNonces.create(capacity = nonceCapacity, timeSource = time, clock = wall)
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
    private class Accepted(val scope: RealThreadTestScope, vararg sources: KtorConnectionSource) {
        private val links = Channel<Connection>(Channel.UNLIMITED)

        init {
            sources.forEach { source -> scope.launch { while (true) links.send(source.accept()) } }
        }

        /** The next emitted link's principal, waiting for it. */
        suspend fun principal(): Principal? = (withTimeout(5_000) { links.receive() } as? PrincipalAttested)?.principal

        /** The next emitted link, waiting for it. */
        suspend fun next(): Connection = withTimeout(5_000) { links.receive() }

        /** A link emitted already, or `null`. */
        fun poll(): Connection? = links.tryReceive().getOrNull()
    }

    private fun ApplicationTestBuilder.wsClient(): HttpClient = createClient { install(ClientWebSockets) }

    private suspend fun DefaultClientWebSocketSession.closeCode(): HubCloseCode? =
        withTimeout(5_000) { closeReason.await() }?.code?.let(HubCloseCode::fromCode)

    /** The close code the link closed with within [wait], or `null` when it is still open then. */
    private suspend fun DefaultClientWebSocketSession.closeCodeWithin(wait: Duration): HubCloseCode? =
        withTimeoutOrNull(wait) { closeReason.await() }?.code?.let(HubCloseCode::fromCode)

    /** The close code on the wire, whoever chose it. */
    private suspend fun DefaultClientWebSocketSession.rawCloseCode(): Short? = withTimeout(5_000) { closeReason.await() }?.code

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val ROOM = "board-1"
        const val AUDIENCE = "http://localhost"
        const val HUB_PATH = "/hub"
        const val KNOWN_PATH = "/known"
        const val STRANGER_PATH = "/stranger"
        const val REFUSE_PATH = "/refuse"
        const val ADMIT_PATH = "/admit"
        const val OLD_PATH = "/old"
        const val TIMED_PATH = "/timed"
        const val DEVICE_PATH = "/device"
        const val JUDGEMENTS = 4
        const val CONTROL_PATH = "/control"
        val HUB_ID = PeerId("hub")
    }
}
