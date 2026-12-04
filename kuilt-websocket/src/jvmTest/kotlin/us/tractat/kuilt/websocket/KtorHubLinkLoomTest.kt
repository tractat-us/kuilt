@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalRoster
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.gossip.hostedOverlay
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
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.ProofNonces
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import us.tractat.kuilt.websocket.KtorServerLoom.Companion.DEFAULT_PING_PERIOD
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A device dialling a hub as one of its personas (personas Task 7.2, part two): the real
 * [DeviceProofDialer] as a [KtorHubLinkLoom]'s weft, on `testApplication`, against part one's real
 * session-aware accept ([KtorDeviceProof.principal] with a `graphFrameTimeout`) under a [hostedOverlay]
 * with [LinkAdmission.keyed]. Nothing is hand-rolled on either side.
 */
class KtorHubLinkLoomTest {

    /**
     * The graph frame is the first frame the hub reads after the upgrade, and the `MeshHello` is the
     * second. The hub here is a source with no accept, read by the test, so the frames are seen as
     * they arrived. The control is a dial as the device, whose first frame is the hello.
     */
    @Test
    fun graphPartIsTheFirstFrameAfterUpgrade() =
        testApplication {
            val rig = Rig.create(this)
            val raw = KtorConnectionSource(application, RAW_PATH)
            val dials = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            val sent = mutableListOf<HubDialContext>()
            val phone = rig.phone()
            val persona = phone.persona()
            try {
                val loom = phone.loom(rig, RAW_URL) { dialer -> dialer.hubDialContext(RAW_URL, persona, LABEL).also { sent += it } }
                dials.async { loom.weave(rig.rendezvous(RAW_URL)) }
                val asPersona = withTimeout(TIMEOUT) { raw.accept().incoming.take(2).toList() }
                val deviceLoom = phone.loom(rig, RAW_URL) { dialer -> dialer.hubDialContext(RAW_URL, ActAs.Device, LABEL) }
                dials.async { deviceLoom.weave(rig.rendezvous(RAW_URL)) }
                val asDevice = withTimeout(TIMEOUT) { raw.accept().incoming.first() }
                assertAll(
                    { assertTrue(sent.single().sendsPersonaGraph, "rig: the dial was a persona's") },
                    { assertContentEquals(sent.single().firstFrame, asPersona[0], "the first frame is the persona's graph") },
                    { assertEquals(MESH_HELLO, asPersona[1][0], "the second is the MeshHello") },
                    { assertEquals(MESH_HELLO, asDevice[0], "control: a device dial opens with its hello") },
                )
            } finally {
                dials.cancel()
                rig.close()
            }
        }

    /**
     * End to end: the persona dial is on the keyed hub as the persona with its key, under the id of
     * that key and the caller's label, and the hub's traffic reaches it. The pass is the hub's pass to
     * the persona, which the hub holds valid only through the persona it just proved, so `newcomer`
     * is never asked.
     */
    @Test
    fun aPersonaDialIsOnTheKeyedHubAsThePersonaWithItsKey() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            val hub = rig.personaHub(this)
            try {
                val loom = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val spoke = withTimeout(TIMEOUT) { loom.weave(rig.rendezvous(HUB_URL)) }
                val id = KeyedPeerId(persona.persona.key.id, LABEL).peerId
                val roster = hub.awaitOnRoster(setOf(id))
                val got = hub.sendTo(id, spoke)
                assertAll(
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(persona.persona.key.id, persona.persona.id)), roster[id]) },
                    { assertEquals(emptyList<GrantPresenter>(), rig.newcomers, "the persona's pass let it in") },
                    { assertContentEquals(PAYLOAD, got, "the hub's traffic reaches the persona's link") },
                )
            } finally {
                hub.close()
                rig.close()
            }
        }

    /**
     * One loom, two personas: each dial is its own link, under its own key's id, with its own
     * principal. The weft reads which persona to dial as at each weave, so switching persona builds no
     * new loom, and neither link names the device's own key.
     */
    @Test
    fun eachPersonaGetsItsOwnLink() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val work = phone.persona(seed = 1)
            val home = phone.persona(seed = 2)
            rig.knowsAndAdmits(phone, work)
            rig.knowsAndAdmits(phone, home)
            val hub = rig.personaHub(this)
            var acting: ActAs = work
            try {
                val loom = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, acting, LABEL) }
                withTimeout(TIMEOUT) { loom.weave(rig.rendezvous(HUB_URL)) }
                acting = home
                withTimeout(TIMEOUT) { loom.weave(rig.rendezvous(HUB_URL)) }
                val workId = KeyedPeerId(work.persona.key.id, LABEL).peerId
                val homeId = KeyedPeerId(home.persona.key.id, LABEL).peerId
                val roster = hub.awaitOnRoster(setOf(workId, homeId))
                val deviceKey = phone.store.deviceKey().id
                assertAll(
                    { assertNotEquals(workId, homeId, "one label, two keys, two ids") },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(work.persona.key.id, work.persona.id)), roster[workId]) },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(home.persona.key.id, home.persona.id)), roster[homeId]) },
                    { assertTrue(roster.values.none { deviceKey.value in it.value }, "no link names the device's own key") },
                )
            } finally {
                hub.close()
                rig.close()
            }
        }

    /**
     * A device dialling with part one's dialer, a version 1 proof and no first frame, is still let in
     * by the hub that proves personas, as the device, beside a persona link from another device. So
     * is a device dial through the new loom.
     */
    @Test
    fun v1DialerStillAdmittedAsDevice() =
        testApplication {
            val rig = Rig.create(this)
            val old = rig.phone()
            val new = rig.phone()
            rig.knowsAndAdmits(old)
            rig.knowsAndAdmits(new)
            val hub = rig.personaHub(this)
            try {
                val dialer = DeviceProofDialer(old.store, rig.serverKey, ROOM) { rig.fetchNonce(old.http) }
                val oldId = KeyedPeerId(old.store.deviceKey().id, LABEL).peerId
                val v1 = KtorMeshClientLoom(old.http, rig.dispatcher, oldId, Random(3L), weft = { dialer.dialContext(HUB_URL) })
                withTimeout(TIMEOUT) { v1.weave(rig.rendezvous(HUB_URL)) }
                val asDevice = new.loom(rig, HUB_URL) { it.hubDialContext(HUB_URL, ActAs.Device, LABEL) }
                withTimeout(TIMEOUT) { asDevice.weave(rig.rendezvous(HUB_URL)) }
                val newId = KeyedPeerId(new.store.deviceKey().id, LABEL).peerId
                val roster = hub.awaitOnRoster(setOf(oldId, newId))
                val oldKey = old.store.deviceKey().id
                val newKey = new.store.deviceKey().id
                assertAll(
                    { assertEquals(Principal(oldKey.value), roster[oldId], "the v1 dial is the device, byte for byte") },
                    { assertEquals(Principal(newKey.value), roster[newId], "and so is a device dial on the new loom") },
                )
            } finally {
                hub.close()
                rig.close()
            }
        }

    /**
     * A persona proof the hub refuses (here its nonce is another server's) closes the link with
     * `PersonaUnproven` before the mesh, and the loom throws that as a [HubLinkRefusedException]
     * rather than a handshake that ran out of frames.
     */
    @Test
    fun aRefusedPersonaProofIsATypedRefusal() =
        testApplication {
            val rig = Rig.create(this)
            val elsewhere = DeviceProofGate(InMemoryDeviceKeyStore(), RevocationList.inMemory(), PersonaCache.inMemory(bound = 1), setOf(AUDIENCE), ProofNonces.create(), ROOM)
            val phone = rig.phone()
            val persona = phone.persona()
            val hub = rig.personaHub(this)
            try {
                val dialer = DeviceProofDialer(phone.store, rig.serverKey, ROOM) { elsewhere.issueNonce() }
                val loom = KtorHubLinkLoom(phone.http, rig.dispatcher, { dialer.hubDialContext(HUB_URL, persona, LABEL) }, Random(5L))
                val refused = withTimeout(TIMEOUT) { refusal { loom.weave(rig.rendezvous(HUB_URL)) } }
                assertAll(
                    { assertEquals(HubCloseCode.PersonaUnproven, assertIs<HubLinkRefusedException>(refused).code) },
                    { assertEquals(setOf(HUB_ID), hub.seam.peers.value, "nobody joined") },
                )
            } finally {
                hub.close()
                rig.close()
            }
        }

    /**
     * A hub with no judgement permit to give in time closes the link `Busy`, and the loom throws that
     * as a [HubLinkRefusedException] the caller can back off on. The hub's one permit is held by the
     * test.
     */
    @Test
    fun aHubWithNoPermitToGiveIsATypedRefusal() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            val permits = Semaphore(1).also { it.acquire() }
            val hub = rig.personaHub(this, graphFrameTimeout = 300.milliseconds, judgements = permits)
            try {
                val loom = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val refused = withTimeout(TIMEOUT) { refusal { loom.weave(rig.rendezvous(HUB_URL)) } }
                assertAll(
                    { assertEquals(0, permits.availablePermits, "rig: the hub's only permit is held") },
                    { assertEquals(HubCloseCode.Busy, assertIs<HubLinkRefusedException>(refused).code) },
                )
            } finally {
                hub.close()
                rig.close()
            }
        }

    /**
     * A hub that cannot read the graph frame (the request-only accept, as every hub before part one
     * had) never attests a persona dial, as the persona or as its bare key, though the dial presents
     * that key's own valid pass and the hub's `newcomer` is never asked: it reads the graph as a
     * malformed `MeshHello` and drops the link, so the persona's id never reaches its roster. The
     * spoke's link ends torn. It is not a [HubLinkRefusedException]: such a hub says nothing a dialer
     * could tell from a hub that admitted the link and then dropped it. The control is a device dial
     * on the same hub, on its roster as the device.
     */
    @Test
    fun aHubThatReadsNoGraphNeverAttestsAPersonaDial() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            rig.passTo(phone, persona.persona.key.id)
            rig.knowsAndAdmits(phone)
            val hub = rig.requestOnlyHub(this)
            try {
                val personaLoom = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val personaId = KeyedPeerId(persona.persona.key.id, LABEL).peerId
                val outcome = withTimeout(TIMEOUT) {
                    try {
                        personaLoom.weave(rig.rendezvous(HUB_URL)).state.first { it is SeamState.Torn }
                    } catch (failure: Exception) {
                        failure
                    }
                }
                val deviceLoom = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, ActAs.Device, LABEL) }
                withTimeout(TIMEOUT) { deviceLoom.weave(rig.rendezvous(HUB_URL)) }
                val deviceKey = phone.store.deviceKey().id
                val deviceId = KeyedPeerId(deviceKey, LABEL).peerId
                val roster = hub.awaitOnRoster(setOf(deviceId))
                assertAll(
                    { assertFalse(outcome is HubLinkRefusedException, "no hub code to read: got $outcome") },
                    { assertNull(roster[personaId], "the persona's id never reached the roster") },
                    { assertEquals(Principal(deviceKey.value), roster[deviceId], "control: the device dial is let in") },
                    { assertFalse(personaId in hub.seam.peers.value, "nor the hub's peers") },
                    { assertEquals(emptyList<GrantPresenter>(), rig.newcomers, "rig: nobody was put to newcomer") },
                )
            } finally {
                hub.close()
                rig.close()
            }
        }

    private suspend fun refusal(block: suspend () -> Any?): Throwable? =
        try {
            block()
            null
        } catch (failure: HubLinkRefusedException) {
            failure
        }

    /** A device: its key store, its personas, and a client of its own. */
    private class Phone(val store: InMemoryDeviceKeyStore, val http: HttpClient) {
        suspend fun persona(seed: Int = 1): ActAs.Persona = ActAs.Persona(personaStore().mint(Random(seed)), personaStore())

        private var opened: PersonaStore? = null

        private suspend fun personaStore(): PersonaStore =
            opened ?: PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme).also { opened = it }

        fun loom(rig: Rig, url: String, dial: suspend (DeviceProofDialer) -> HubDialContext): KtorHubLinkLoom {
            val dialer = DeviceProofDialer(store, rig.serverKey, ROOM) { rig.fetchNonce(http) }
            return KtorHubLinkLoom(http, rig.dispatcher, { dial(dialer) }, Random(7L))
        }
    }

    /** A hub's seam and roster, and the scope it runs in. */
    private class Hub(val seam: Seam, private val scope: CoroutineScope) {
        val roster: PrincipalRoster = assertIs<PrincipalRoster>(seam)

        suspend fun awaitOnRoster(ids: Set<PeerId>): Map<PeerId, Principal> =
            withTimeout(TIMEOUT) { roster.attestedPrincipals.first { it.keys.containsAll(ids) } }

        suspend fun sendTo(id: PeerId, spoke: Seam): ByteArray? {
            val received = scope.async { withTimeoutOrNull(2.seconds) { spoke.incoming.first { it.toByteArray().contentEquals(PAYLOAD) } } }
            seam.sendTo(id, PAYLOAD)
            return received.await()?.let(Swatch::toByteArray)
        }

        fun close() = scope.cancel()
    }

    /** A server: its key, gate, persona cache and nonce route, and what its `newcomer` was asked. */
    private class Rig(
        private val builder: ApplicationTestBuilder,
        val dispatcher: CoroutineDispatcher,
        val server: InMemoryDeviceKeyStore,
        val serverKey: DidKey,
        val personas: PersonaCache,
        val gate: DeviceProofGate,
        private val dials: CoroutineScope,
    ) {
        val newcomers = mutableListOf<GrantPresenter>()

        fun phone(): Phone = Phone(InMemoryDeviceKeyStore(), builder.createClient { install(ClientWebSockets) })

        fun rendezvous(url: String): Rendezvous =
            Rendezvous.Existing(WebSocketAdvertisement(url = url, serverPeerId = HUB_ID, sessionName = "spoke"))

        suspend fun fetchNonce(http: HttpClient): ByteArray = WIRE_BASE64.decode(http.get(KtorDeviceProof.NONCE_PATH).bodyAsText())

        /** The hub has admitted [persona] of [phone] before: it holds its graph, and has issued it a pass. */
        suspend fun knowsAndAdmits(phone: Phone, persona: ActAs.Persona) {
            val graph = assertNotNull(persona.personas.graph(persona.persona.id))
            personas.merge(persona.persona.id, graph.statements, presenterAdmitted = true)
            val now = Clock.System.now().toEpochMilliseconds()
            phone.store.keepGrant(Grant.issue(server.deviceKey(), GrantAuthority.Key(serverKey), GrantSubject.Persona(persona.persona.id), GrantScope.AnyRoomOfIssuer, now, Grant.NO_EXPIRY))
        }

        /** The hub has admitted [phone] as itself before, and has issued its key a pass. */
        suspend fun knowsAndAdmits(phone: Phone) = passTo(phone, phone.store.deviceKey().id)

        /** A pass from the hub to [key], kept in [phone]'s store, dated a moment after any before it. */
        suspend fun passTo(phone: Phone, key: DidKey) {
            val now = Clock.System.now().toEpochMilliseconds() + 1
            phone.store.keepGrant(Grant.issue(server.deviceKey(), key, GrantScope.AnyRoomOfIssuer, now, Grant.NO_EXPIRY))
        }

        /** A keyed hub on part one's session-aware accept. */
        suspend fun personaHub(
            app: ApplicationTestBuilder,
            graphFrameTimeout: Duration = 10.seconds,
            judgements: Semaphore = Semaphore(4),
        ): Hub = hub(
            KtorConnectionSource(
                app.application,
                HUB_PATH,
                DEFAULT_PING_PERIOD,
                KtorDeviceProof.principal(gate, { newcomers += it; false }, graphFrameTimeout, judgements),
            ),
        )

        /** A keyed hub on the request-only accept, which reads no first frame. */
        suspend fun requestOnlyHub(app: ApplicationTestBuilder): Hub = hub(
            KtorConnectionSource(
                app.application,
                HUB_PATH,
                principalExtractor = KtorDeviceProof.principal(gate, { newcomers += GrantPresenter.Key(it); false }),
            ),
        )

        private suspend fun hub(source: KtorConnectionSource): Hub {
            val scope = CoroutineScope(currentCoroutineContext() + Job())
            return Hub(scope.hostedOverlay(HUB_ID, source, dispatcher, Random(1L), admission = LinkAdmission.keyed()), scope)
        }

        fun close() = dials.cancel()

        companion object {
            suspend fun create(builder: ApplicationTestBuilder): Rig {
                val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
                val server = InMemoryDeviceKeyStore()
                val personas = PersonaCache.inMemory(bound = 8)
                val gate = DeviceProofGate(server, RevocationList.inMemory(), personas, setOf(AUDIENCE), ProofNonces.create(), ROOM)
                builder.application.routing { deviceProofNonce(gate) }
                return Rig(builder, dispatcher, server, server.deviceKey().id, personas, gate, CoroutineScope(currentCoroutineContext() + SupervisorJob()))
            }
        }
    }

    private companion object {
        const val ROOM = "board-1"
        const val AUDIENCE = "http://localhost"
        const val HUB_PATH = "/hub"
        const val HUB_URL = "ws://localhost$HUB_PATH"
        const val RAW_PATH = "/raw"
        const val RAW_URL = "ws://localhost$RAW_PATH"
        const val LABEL = "tab-1"
        const val TIMEOUT = 5_000L
        const val MESH_HELLO: Byte = 0x01
        val HUB_ID = PeerId("hub")
        val PAYLOAD = byteArrayOf(9, 8, 7)
    }
}
