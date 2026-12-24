@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.MuxClientLoom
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
import us.tractat.kuilt.identity.DeviceProofVerdict
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantPresenter
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.GrantVerdict
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.ProofNonces
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.withoutJobOrHandler
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import us.tractat.kuilt.websocket.KtorServerLoom.Companion.DEFAULT_PING_PERIOD
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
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
            // Safe (#4423): only async runs on it, and an async keeps its throw in its Deferred.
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
                hub.assertNoneEscaped()
            } finally {
                hub.close()
            }
        }

    /**
     * A persona dial whose rendezvous chooses another label under the persona's key (#3954) is on the
     * keyed hub as the chosen id, and still as the persona with its key: the chosen id rides the
     * dial's proof and graph frame. A dial that announced the chosen id without them would reach
     * this hub unproven, and the roster wait would time out.
     */
    @Test
    fun aPersonaDialUnderAChosenLabelIsOnTheKeyedHubAsThePersona() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            val hub = rig.personaHub(this)
            try {
                val loom = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val chosen = KeyedPeerId(persona.persona.key.id, "chosen").peerId
                val advertisement = WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "spoke")
                val spoke = withTimeout(TIMEOUT) { loom.weave(Rendezvous.Existing(advertisement, selfId = chosen)) }
                val roster = hub.awaitOnRoster(setOf(chosen))
                assertAll(
                    { assertEquals(chosen, spoke.selfId, "the spoke presents the chosen id") },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(persona.persona.key.id, persona.persona.id)), roster[chosen]) },
                    { assertFalse(KeyedPeerId(persona.persona.key.id, LABEL).peerId in roster, "the dial's own id is not on the roster") },
                    { assertEquals(emptyList<GrantPresenter>(), rig.newcomers, "the persona's pass let it in") },
                )
                hub.assertNoneEscaped()
            } finally {
                hub.close()
            }
        }

    /**
     * A room acting as a persona, joined over a `MuxClientLoom` over this loom built with
     * `keyedHub = true`, presents its derived id as the label under the persona's key, and the keyed
     * hub admits each room's link as the persona with that key (#3954, 5c). Two rooms are two links
     * under one key, with two labels, each the plain id the persona derives for that room. No id is
     * passed to the join: the declaration is what keys them. Without it the hub refuses the plain id
     * (`aPersonaRoomOnAnUndeclaredLoomIsRefusedByTheKeyedHub`).
     */
    @Test
    fun aPersonaRoomOverAMuxIsOnTheKeyedHubUnderItsDerivedLabel() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            val hub = rig.personaHub(this)
            val rooms = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            try {
                val link = phone.loom(rig, HUB_URL, keyedHub = true) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val (loom, factory) = phone.rooms(rig, link, rooms, persona)
                val tableA = WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "table-a")
                val tableB = WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "table-b")
                val key = persona.persona.key.id
                fun underKey(tag: WebSocketAdvertisement) =
                    KeyedPeerId(key, assertNotNull(SeamRoomFactory.derivedPeerId(persona, tag, InMemoryLoom())).value).peerId

                val inA = withTimeout(TIMEOUT) { factory.join(tableA, memberName = "Ada") }
                val inB = withTimeout(TIMEOUT) { factory.join(tableB, memberName = "Ada") }
                val roster = withTimeoutOrNull(TIMEOUT) { hub.roster.attestedPrincipals.first { it.keys.containsAll(setOf(inA.selfId, inB.selfId)) } }
                val asPersona = HubPrincipal.of(GrantPresenter.PersonaKey(key, persona.persona.id))

                assertAll(
                    { assertTrue(link.capability().keyedPeerIds, "rig: the hub link says its ids are keyed") },
                    { assertEquals(underKey(tableA), inA.selfId, "room A presents its derived id under the persona's key") },
                    { assertEquals(underKey(tableB), inB.selfId, "room B presents its own") },
                    { assertEquals(SeamRoomFactory.derivedPeerId(persona, tableA, loom), inA.selfId, "the id known before the join") },
                    { assertNotEquals(inA.selfId, inB.selfId, "two rooms, two labels") },
                    { assertEquals(asPersona, roster?.get(inA.selfId), "the keyed hub admits room A's link as the persona with its key") },
                    { assertEquals(asPersona, roster?.get(inB.selfId), "and room B's") },
                )
                inB.leave()
                inA.leave()
                rooms.assertNoneEscaped()
                hub.assertNoneEscaped()
            } finally {
                rooms.cancel()
                hub.close()
            }
        }

    /**
     * An explicit id still wins over the derived one, and a keyed hub admits it under its label, over a
     * loom that was not declared keyed: the caller's own [KeyedPeerId] is the way onto a keyed hub
     * without the declaration.
     */
    @Test
    fun anExplicitIdStillWinsOnTheKeyedHub() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            val hub = rig.personaHub(this)
            val rooms = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            try {
                val link = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val (loom, factory) = phone.rooms(rig, link, rooms, persona)
                val table = WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "table")
                val explicit = KeyedPeerId(persona.persona.key.id, "tab-9").peerId

                val joined = withTimeout(TIMEOUT) { factory.join(table, memberName = "Ada", peerId = explicit) }
                val roster = withTimeoutOrNull(TIMEOUT) { hub.roster.attestedPrincipals.first { explicit in it } }

                assertAll(
                    { assertFalse(link.capability().keyedPeerIds, "rig: the loom was not declared keyed") },
                    { assertNotEquals(SeamRoomFactory.derivedPeerId(persona, table, loom), explicit, "rig: not the derived id") },
                    { assertEquals(explicit, joined.selfId, "the room presents the explicit id") },
                    { assertEquals(HubPrincipal.of(GrantPresenter.PersonaKey(persona.persona.key.id, persona.persona.id)), roster?.get(explicit), "and the hub admits it") },
                )
                joined.leave()
                rooms.assertNoneEscaped()
                hub.assertNoneEscaped()
            } finally {
                rooms.cancel()
                hub.close()
            }
        }

    /**
     * By default the loom is not declared keyed, so a persona room presents its plain derived id, which
     * no one can tie to its other rooms, and a keyed hub refuses that link as it always did.
     */
    @Test
    fun aPersonaRoomOnAnUndeclaredLoomIsRefusedByTheKeyedHub() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            val hub = rig.personaHub(this)
            val rooms = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            try {
                val link = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val (loom, factory) = phone.rooms(rig, link, rooms, persona)
                val table = WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "table")
                val plain = assertNotNull(SeamRoomFactory.derivedPeerId(persona, table, loom))

                val joined = withTimeout(TIMEOUT) { factory.join(table, memberName = "Ada") }
                val roster = withTimeoutOrNull(2.seconds) { hub.roster.attestedPrincipals.first { plain in it } }

                assertAll(
                    { assertFalse(link.capability().keyedPeerIds, "rig: the loom is not declared keyed by default") },
                    { assertTrue(plain.value.startsWith("kp-"), "the room derives the plain id, got $plain") },
                    { assertEquals(plain, joined.selfId, "and presents it") },
                    { assertNull(roster, "the keyed hub never admits it") },
                )
                joined.leave()
                rooms.assertNoneEscaped()
                hub.assertNoneEscaped()
            } finally {
                rooms.cancel()
                hub.close()
            }
        }

    /**
     * A persona room on a declared-keyed loom whose weft dials as the device is refused before the
     * upgrade: its id is keyed under the persona's key, the dial's proof under the device's, and one
     * link carrying both would tell even an open hub that the device and the persona are one. The hub
     * records every upgrade it is sent and records none.
     */
    @Test
    fun aChosenIdUnderAnotherKeyThanTheDialsIsRefusedBeforeTheUpgrade() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            val hub = rig.requestOnlyHub(this)
            val rooms = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            try {
                val link = phone.loom(rig, HUB_URL, keyedHub = true) { dialer -> dialer.hubDialContext(HUB_URL, ActAs.Device, LABEL) }
                val (loom, factory) = phone.rooms(rig, link, rooms, persona)
                val table = WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "table")
                val chosen = assertNotNull(SeamRoomFactory.derivedPeerId(persona, table, loom))

                val refused = withTimeout(TIMEOUT) { assertFailsWith<IllegalArgumentException> { factory.join(table, memberName = "Ada") } }

                val chosenKey = KeyedPeerId.parse(chosen).key
                val deviceKey = phone.store.deviceKey().id
                assertAll(
                    { assertEquals(persona.persona.key.id, chosenKey, "rig: the room chose an id under the persona's key") },
                    { assertNotEquals(persona.persona.key.id, deviceKey, "rig: the device's key is another") },
                    { assertTrue("keyed under" in refused.message.orEmpty(), "refused for its key: ${refused.message}") },
                    { assertEquals(emptyList<Pair<String?, Principal?>>(), rig.extracted, "no upgrade reached the hub") },
                )
                rooms.assertNoneEscaped()
                hub.assertNoneEscaped()
            } finally {
                rooms.cancel()
                hub.close()
            }
        }

    /**
     * Two tabs of one device, sharing its key store, as one persona in one room on a keyed hub
     * (#4256): each tab's factory has its own instance, so each room presents its own label under the
     * persona's key, and the hub admits both links side by side.
     */
    @Test
    fun twoTabsOfOnePersonaAreTwoLinksOnTheKeyedHub() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            val hub = rig.personaHub(this)
            val rooms = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            try {
                // Two tabs: one key store, one persona, each its own socket and its own factory.
                val link1 = phone.loom(rig, HUB_URL, keyedHub = true) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val link2 = phone.loom(rig, HUB_URL, keyedHub = true) { dialer -> dialer.hubDialContext(HUB_URL, persona, "tab-2") }
                val (loom1, tab1) = phone.rooms(rig, link1, rooms, persona, instance = "tab-1")
                val (_, tab2) = phone.rooms(rig, link2, rooms, persona, instance = "tab-2")
                val table = WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "table")

                val in1 = withTimeout(TIMEOUT) { tab1.join(table, memberName = "Ada") }
                val in2 = withTimeout(TIMEOUT) { tab2.join(table, memberName = "Ada") }
                val roster = withTimeoutOrNull(TIMEOUT) { hub.roster.attestedPrincipals.first { it.keys.containsAll(setOf(in1.selfId, in2.selfId)) } }
                val asPersona = HubPrincipal.of(GrantPresenter.PersonaKey(persona.persona.key.id, persona.persona.id))
                val keyOf2 = KeyedPeerId.parseOrNull(in2.selfId)?.key

                assertAll(
                    { assertNotEquals(in1.selfId, in2.selfId, "two instances, two ids") },
                    { assertEquals(SeamRoomFactory.derivedPeerId(persona, table, loom1, "tab-1"), in1.selfId, "tab 1 presents its instance's id") },
                    { assertEquals(persona.persona.key.id, keyOf2, "tab 2's id is a label under the persona's key") },
                    { assertEquals(asPersona, roster?.get(in1.selfId), "the keyed hub admits tab 1") },
                    { assertEquals(asPersona, roster?.get(in2.selfId), "and tab 2, beside it") },
                )
                in2.leave()
                in1.leave()
                rooms.assertNoneEscaped()
                hub.assertNoneEscaped()
            } finally {
                rooms.cancel()
                hub.close()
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
                hub.assertNoneEscaped()
            } finally {
                hub.close()
            }
        }

    /**
     * A device dialling with part one's dialer, which sends no first frame and, since protocol 17, a
     * version 2 proof naming no persona (personas Task 10.1), is let in by the hub that proves
     * personas, as the device, beside a persona link from another device. So is a device dial through
     * the new loom. `KtorDeviceProofTest` covers the version 1 proof this dialer once sent.
     */
    @Test
    fun partOnesDialerIsAdmittedAsDevice() =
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
                val partOne = KtorMeshClientLoom(old.http, rig.dispatcher, oldId, Random(3L), weft = { dialer.dialContext(HUB_URL) })
                withTimeout(TIMEOUT) { partOne.weave(rig.rendezvous(HUB_URL)) }
                val asDevice = new.loom(rig, HUB_URL) { it.hubDialContext(HUB_URL, ActAs.Device, LABEL) }
                withTimeout(TIMEOUT) { asDevice.weave(rig.rendezvous(HUB_URL)) }
                val newId = KeyedPeerId(new.store.deviceKey().id, LABEL).peerId
                val roster = hub.awaitOnRoster(setOf(oldId, newId))
                val oldKey = old.store.deviceKey().id
                val newKey = new.store.deviceKey().id
                assertAll(
                    { assertEquals(Principal(oldKey.value), roster[oldId], "part one's dial is the device, byte for byte") },
                    { assertEquals(Principal(newKey.value), roster[newId], "and so is a device dial on the new loom") },
                )
                hub.assertNoneEscaped()
            } finally {
                hub.close()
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
                hub.assertNoneEscaped()
            } finally {
                hub.close()
            }
        }

    /**
     * A hub with no judgement permit to give in time closes the link `Busy`, and the loom throws that
     * as a [HubLinkRefusedException] the caller can back off on. The hub's one permit is held by the
     * test. Its wait is real time, and long enough that the graph frame is in before it ends: a frame
     * still in flight at the deadline would close the link `GraphTimeout` instead.
     */
    @Test
    fun aHubWithNoPermitToGiveIsATypedRefusal() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            val permits = Semaphore(1).also { it.acquire() }
            val hub = rig.personaHub(this, graphFrameTimeout = 3.seconds, judgements = permits)
            try {
                val loom = phone.loom(rig, HUB_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val refused = withTimeout(TIMEOUT) { refusal { loom.weave(rig.rendezvous(HUB_URL)) } }
                assertAll(
                    { assertEquals(0, permits.availablePermits, "rig: the hub's only permit is held") },
                    { assertEquals(HubCloseCode.Busy, assertIs<HubLinkRefusedException>(refused).code) },
                )
                hub.assertNoneEscaped()
            } finally {
                hub.close()
            }
        }

    /**
     * A dial goes only where its proof is made out to. The weft signs for the hub's URL; the
     * advertisement names another. Neither loom sends that hostile server anything: no upgrade, so no
     * proof, no pass, and no graph frame for it to relay to the real hub while the nonce is fresh.
     * Each throws before the upgrade instead. The hostile server records every upgrade it is sent, and
     * the control, a dial signed for the hostile URL itself, shows the recorder hears one.
     */
    @Test
    fun aDialToAnotherUrlThanItsProofsSendsNothing() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            val hostile = Hostile(application)
            // Safe (#4423): only async runs on it, and an async keeps its throw in its Deferred.
            val dials = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            try {
                val personaLoom = phone.loom(rig, HOSTILE_URL) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val dialer = DeviceProofDialer(phone.store, rig.serverKey, ROOM) { rig.fetchNonce(phone.http) }
                val meshLoom = KtorMeshClientLoom(phone.http, rig.dispatcher, PeerId("mesh"), Random(3L), weft = { dialer.dialContext(HUB_URL) })
                val asPersona = hostile.firstOf(dials) { personaLoom.weave(rig.rendezvous(HOSTILE_URL)) }
                val asDevice = hostile.firstOf(dials) { meshLoom.weave(rig.rendezvous(HOSTILE_URL)) }
                val heardBeforeControl = hostile.heard.toList()
                val control = phone.loom(rig, HOSTILE_URL) { it.hubDialContext(HOSTILE_URL, persona, LABEL) }
                val controlHeard = hostile.firstOf(dials) { control.weave(rig.rendezvous(HOSTILE_URL)) }
                assertAll(
                    { assertIs<IllegalArgumentException>(asPersona, "the persona dial: got $asPersona") },
                    { assertIs<IllegalArgumentException>(asDevice, "the device dial: got $asDevice") },
                    { assertEquals(emptyList<Set<String>>(), heardBeforeControl, "the hostile server was sent nothing") },
                    { assertTrue(DeviceProofDialer.PROOF_QUERY_PARAM in assertIs<Set<*>>(controlHeard), "control: the recorder hears a dial: $controlHeard") },
                )
            } finally {
                dials.cancel()
            }
        }

    /**
     * A hub on the request-only accept never attests a persona dial, as the persona or as its bare
     * key, though the dial presents that key's own valid pass: its extractor answers `null` for the
     * persona's upgrade, which this test records, and `newcomer` is never asked. The graph frame then
     * reaches its mesh as a malformed `MeshHello` and the link is dropped, so the persona's id never
     * reaches its roster either. The spoke's link ends torn, not in a [HubLinkRefusedException]: the
     * hub says nothing a dialer could tell from a hub that admitted the link and then dropped it. The
     * control is a device dial on the same hub, attested and on its roster as the device.
     */
    @Test
    fun theRequestOnlyAcceptNeverAttestsAPersonaDial() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            rig.knowsAndAdmits(phone, persona)
            rig.passTo(phone, persona.persona.key.id)
            rig.knowsAndAdmits(phone)
            val hub = rig.requestOnlyHub(this)
            try {
                val personaId = KeyedPeerId(persona.persona.key.id, LABEL).peerId
                val outcome = phone.dialToTheEnd(rig, hub, personaId) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val deviceKey = phone.store.deviceKey().id
                val deviceId = KeyedPeerId(deviceKey, LABEL).peerId
                withTimeout(TIMEOUT) { phone.loom(rig, HUB_URL) { it.hubDialContext(HUB_URL, ActAs.Device, LABEL) }.weave(rig.rendezvous(HUB_URL)) }
                val roster = hub.awaitOnRoster(setOf(deviceId))
                assertAll(
                    { assertEquals(listOf<Pair<String?, Principal?>>(personaId.value to null), rig.extracted.filter { it.first == personaId.value }, "the accept attested nothing for the persona dial") },
                    { assertEquals(listOf<Pair<String?, Principal?>>(deviceId.value to Principal(deviceKey.value)), rig.extracted.filter { it.first == deviceId.value }, "control: it attested the device dial") },
                    { assertTrue(outcome is SeamState.Torn || (outcome is Exception && outcome !is HubLinkRefusedException), "the link ends, torn or failed, with no hub code to read: got $outcome") },
                    { assertNull(roster[personaId], "the persona's id never reached the roster") },
                    { assertFalse(personaId in hub.seam.peers.value, "nor the hub's peers") },
                    { assertEquals(emptyList<GrantPresenter>(), rig.newcomers, "nobody was put to newcomer") },
                )
                hub.assertNoneEscaped()
            } finally {
                hub.close()
            }
        }

    /**
     * A hub from before personas (its accept as it was when hub links were first proved) attests the
     * bare key of any proof that checks out, a persona's version 2 proof included, and here its
     * `newcomer` admits every key. Only the order of the frames keeps a persona dial off it: the graph
     * frame comes first, the hub's mesh reads it as a malformed `MeshHello` and drops the link, so the
     * persona's key never reaches the roster. The rig shows the hub did attest the bare key at the
     * upgrade, so the roster's silence is the frame order's doing. The control is a device dial.
     */
    @Test
    fun aHubFromBeforePersonasNeverAttestsAPersonaDial() =
        testApplication {
            val rig = Rig.create(this)
            val phone = rig.phone()
            val persona = phone.persona()
            val hub = rig.hubFromBeforePersonas(this)
            try {
                val personaKey = persona.persona.key.id
                val personaId = KeyedPeerId(personaKey, LABEL).peerId
                val outcome = phone.dialToTheEnd(rig, hub, personaId) { dialer -> dialer.hubDialContext(HUB_URL, persona, LABEL) }
                val deviceKey = phone.store.deviceKey().id
                val deviceId = KeyedPeerId(deviceKey, LABEL).peerId
                withTimeout(TIMEOUT) { phone.loom(rig, HUB_URL) { it.hubDialContext(HUB_URL, ActAs.Device, LABEL) }.weave(rig.rendezvous(HUB_URL)) }
                val roster = hub.awaitOnRoster(setOf(deviceId))
                assertAll(
                    { assertEquals(listOf<Pair<String?, Principal?>>(personaId.value to Principal(personaKey.value)), rig.extracted.filter { it.first == personaId.value }, "rig: the old hub attested the persona's bare key at the upgrade") },
                    { assertTrue(outcome is SeamState.Torn || (outcome is Exception && outcome !is HubLinkRefusedException), "the link ends, torn or failed, with no hub code to read: got $outcome") },
                    { assertNull(roster[personaId], "the persona's key never reached the roster") },
                    { assertFalse(personaId in hub.seam.peers.value, "nor the hub's peers") },
                    { assertEquals(Principal(deviceKey.value), roster[deviceId], "control: the device dial is on the roster") },
                )
                hub.assertNoneEscaped()
            } finally {
                hub.close()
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

        /**
         * Dials [hub] as [dial] says, under [id], and answers what settled the link first: the seam
         * torn, the dial's failure, or [id] on the hub's roster, as `"on the roster as <principal>"`.
         */
        suspend fun dialToTheEnd(rig: Rig, hub: Hub, id: PeerId, dial: suspend (DeviceProofDialer) -> HubDialContext): Any =
            withTimeout(TIMEOUT) {
                try {
                    val seam = loom(rig, HUB_URL, dial = dial).weave(rig.rendezvous(HUB_URL))
                    merge(
                        seam.state.filter { it is SeamState.Torn },
                        hub.roster.attestedPrincipals.filter { id in it }.map { "on the roster as ${it[id]}" },
                    ).first()
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure
                }
            }

        fun loom(rig: Rig, url: String, keyedHub: Boolean = false, dial: suspend (DeviceProofDialer) -> HubDialContext): KtorHubLinkLoom {
            val dialer = DeviceProofDialer(store, rig.serverKey, ROOM) { rig.fetchNonce(http) }
            return KtorHubLinkLoom(http, rig.dispatcher, { dial(dialer) }, Random(7L), keyedHub = keyedHub)
        }

        /**
         * A persona room factory over a `MuxClientLoom` over [link], dialling the hub at [HUB_URL], built
         * with [instance].
         */
        fun rooms(
            rig: Rig,
            link: KtorHubLinkLoom,
            scope: CoroutineScope,
            persona: ActAs.Persona,
            instance: String? = null,
        ): Pair<MuxClientLoom, SeamRoomFactory> {
            val loom = MuxClientLoom(link, rig.rendezvous(HUB_URL), scope) { rv ->
                when (rv) {
                    is Rendezvous.New -> rv.pattern.sessionName
                    is Rendezvous.Existing -> rv.tag.sessionName
                }
            }
            return loom to SeamRoomFactory(loom, scope, { Clock.System.now() }, store, actAs = { persona }, deviceId = { "the-phone" }, instance = instance)
        }
    }

    /** A hub's seam and roster, and the scope it runs in. */
    private class Hub(val seam: Seam, private val scope: RealThreadTestScope) {
        val roster: PrincipalRoster = assertIs<PrincipalRoster>(seam)

        suspend fun awaitOnRoster(ids: Set<PeerId>): Map<PeerId, Principal> =
            withTimeout(TIMEOUT) { roster.attestedPrincipals.first { it.keys.containsAll(ids) } }

        suspend fun sendTo(id: PeerId, spoke: Seam): ByteArray? {
            val received = scope.async { withTimeoutOrNull(2.seconds) { spoke.incoming.first { it.toByteArray().contentEquals(PAYLOAD) } } }
            seam.sendTo(id, PAYLOAD)
            return received.await()?.let(Swatch::toByteArray)
        }

        fun close() = scope.cancel()

        fun assertNoneEscaped() = scope.assertNoneEscaped()
    }

    /**
     * A server at [HOSTILE_PATH] that records the query parameter names of every upgrade it is sent,
     * and attests nothing.
     */
    private class Hostile(application: Application) {
        val heard = mutableListOf<Set<String>>()
        private val first = CompletableDeferred<Set<String>>()

        init {
            KtorConnectionSource(application, HOSTILE_PATH, principalExtractor = { call ->
                val names = call.request.queryParameters.names()
                heard += names
                first.complete(names)
                null
            })
        }

        /**
         * What happened first when [dial] ran: the parameter names of an upgrade this server heard, or
         * the dial's own failure, or `null` if it returned.
         */
        suspend fun firstOf(dials: CoroutineScope, dial: suspend () -> Any?): Any? {
            val attempt = dials.async {
                try {
                    dial()
                    null
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure
                }
            }
            return withTimeout(TIMEOUT) {
                select {
                    attempt.onAwait { it }
                    first.onAwait { it }
                }
            }
        }
    }

    /** A server: its key, gate, persona cache and nonce route, and what its `newcomer` was asked. */
    private class Rig(
        private val builder: ApplicationTestBuilder,
        val dispatcher: CoroutineDispatcher,
        val server: InMemoryDeviceKeyStore,
        val serverKey: DidKey,
        val personas: PersonaCache,
        val gate: DeviceProofGate,
    ) {
        val newcomers = mutableListOf<GrantPresenter>()

        /** What a request-reading hub's extractor answered, by the `?peer=` of the upgrade it read. */
        val extracted = mutableListOf<Pair<String?, Principal?>>()

        fun phone(): Phone = Phone(InMemoryDeviceKeyStore(), builder.createClient { install(ClientWebSockets) })

        fun rendezvous(url: String): Rendezvous =
            Rendezvous.Existing(WebSocketAdvertisement(url = url, serverPeerId = HUB_ID, sessionName = "spoke"))

        suspend fun fetchNonce(http: HttpClient): ByteArray = WIRE_BASE64.decode(http.get(KtorDeviceProof.NONCE_PATH).bodyAsText())

        /** The hub has admitted [persona] of [phone] before: it holds its graph, and has issued it a pass. */
        suspend fun knowsAndAdmits(phone: Phone, persona: ActAs.Persona) {
            val graph = assertNotNull(persona.personas.graph(persona.persona.id))
            personas.merge(persona.persona.id, graph.statements, presenterAdmitted = true, now = 0)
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
        suspend fun requestOnlyHub(app: ApplicationTestBuilder): Hub =
            recordingHub(app, KtorDeviceProof.principal(gate, { newcomers += GrantPresenter.Key(it); false }))

        /**
         * A keyed hub whose accept is the request-only one as it was before personas: a proof that
         * checks out is attested as its bare key, whether or not it claims a persona, and its
         * `newcomer` admits every key it is asked about.
         */
        suspend fun hubFromBeforePersonas(app: ApplicationTestBuilder): Hub =
            recordingHub(app) { call ->
                when (val verdict = call.deviceProof(gate)) {
                    is DeviceProofVerdict.Proven ->
                        verdict.key.takeIf { verdict.pass == GrantVerdict.Valid || newcomers.add(GrantPresenter.Key(it)) }?.let { Principal(it.value) }
                    else -> null
                }
            }

        private suspend fun recordingHub(app: ApplicationTestBuilder, extractor: suspend (ApplicationCall) -> Principal?): Hub = hub(
            KtorConnectionSource(
                app.application,
                HUB_PATH,
                principalExtractor = { call -> extractor(call).also { extracted += call.request.queryParameters[PEER_QUERY_PARAM] to it } },
            ),
        )

        private suspend fun hub(source: KtorConnectionSource): Hub {
            val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            return Hub(scope.hostedOverlay(HUB_ID, source, dispatcher, Random(1L), admission = LinkAdmission.keyed()), scope)
        }

        companion object {
            suspend fun create(builder: ApplicationTestBuilder): Rig {
                val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
                val server = InMemoryDeviceKeyStore()
                val personas = PersonaCache.inMemory(bound = 8)
                val gate = DeviceProofGate(server, RevocationList.inMemory(), personas, setOf(AUDIENCE), ProofNonces.create(), ROOM)
                builder.application.routing { deviceProofNonce(gate) }
                return Rig(builder, dispatcher, server, server.deviceKey().id, personas, gate)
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
        const val HOSTILE_PATH = "/hostile"
        const val HOSTILE_URL = "ws://localhost$HOSTILE_PATH"
        const val LABEL = "tab-1"
        const val TIMEOUT = 5_000L
        const val MESH_HELLO: Byte = 0x01
        val HUB_ID = PeerId("hub")
        val PAYLOAD = byteArrayOf(9, 8, 7)
    }
}
