@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * A room acting as a persona presents a peer id derived from the persona's key and the room it dials
 * (personas Task 6.3, #3954): stable across a restart, one per room, one per persona, and known
 * before the join. An explicit id passed to the join always wins, and a room acting as the device
 * keeps its loom's own id.
 *
 * The ids are read where they matter, at the host: [Member.id] is the id the host's seam saw the
 * joiner's frames under. Rooms that must stay apart sit on [InMemoryRoomFabric], whose client loom is
 * a [MuxClientLoom] and weaves one base per chosen id.
 */
class PersonaPeerIdTest {
    private val clock = { kotlin.time.Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    private fun TestScope.joining(loom: Loom, store: DeviceKeyStore, actAs: () -> ActAs) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = actAs, deviceId = { "the-phone" })

    private fun TestScope.hosting(loom: Loom, device: Int) =
        SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(device), actAs = { ActAs.Device })

    private suspend fun personasOn(store: DeviceKeyStore, medium: DurableStore = InMemoryDurableStore()): PersonaStore =
        PersonaStore.open(medium, store, store.keyScheme)

    /**
     * A [MuxClientLoom] over [fabric] whose base says its ids are keyed, as one over a hub link that
     * proves a device key does: the mux passes its base's capability on. The base records each id a
     * base weave chose.
     */
    private fun TestScope.keyedMux(fabric: InMemoryRoomFabric): Pair<KeyedIdLoom, MuxClientLoom> {
        var seed = 0L
        val base = KeyedIdLoom(
            object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam = fabric.clientSeam(rendezvous.selfId ?: PeerId("bob"), Random(seed++))
            },
        )
        val loom = MuxClientLoom(base, Rendezvous.New(Pattern("bob")), backgroundScope) { rv ->
            when (rv) {
                is Rendezvous.New -> rv.pattern.sessionName
                is Rendezvous.Existing -> rv.tag.sessionName
            }
        }
        return base to loom
    }

    /** `<did:key>/<label>`, spelled out rather than formatted by the code under test. */
    private fun keyedId(persona: ActAs.Persona, label: PeerId?): PeerId =
        PeerId(persona.persona.key.id.value + "/" + assertNotNull(label, "a persona derives a label").value)

    private fun TestScope.fabric(): InMemoryRoomFabric {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        return InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
    }

    /**
     * A new factory over the same stores, after the persona store is opened again from its medium,
     * derives the same id. The key store is the same instance, as a platform store is the same keys
     * after a restart.
     */
    @Test
    fun derivedPeerIdIsStableAcrossARestart() = runTest {
        val store = fakeKeyStore(70)
        val medium = InMemoryDurableStore()
        val before = personasOn(store, medium)
        val minted = before.mint(Random(1))
        val tag = InMemoryTag("table-7")
        val first = SeamRoomFactory.derivedPeerId(ActAs.Persona(minted, before), tag, InMemoryLoom())

        val after = personasOn(store, medium)
        val reread = after.personas().single { it.id == minted.id }
        val second = SeamRoomFactory.derivedPeerId(ActAs.Persona(reread, after), tag, InMemoryLoom())

        assertAll(
            { assertTrue(assertNotNull(first).value.startsWith("kp-"), "a persona derives a kp- id, got $first") },
            { assertEquals(first, second, "the same persona in the same room after a restart") },
        )
    }

    /** One device, one room, two personas: the host sees two ids, each the one its persona derives. */
    @Test
    fun twoPersonasInOneRoomGetDifferentIds() = runTest {
        val fabric = fabric()
        val host = hosting(fabric.serverLoom, 71).host(Pattern("table"), admission = open)
        val store = fakeKeyStore(72)
        val personas = personasOn(store)
        val work = ActAs.Persona(personas.mint(Random(2)), personas)
        val home = ActAs.Persona(personas.mint(Random(3)), personas)
        var acting: ActAs = work
        val loom = fabric.clientLoom(PeerId("bob"), Random(1L))
        val factory = joining(loom, store) { acting }
        val tag = InMemoryTag("table")

        val asWork = factory.join(tag, memberName = "Bob")
        acting = home
        val asHome = factory.join(tag, memberName = "Bob")
        val ids = host.roster.first { it.size == 2 }.associate { it.persona to it.id }

        assertAll(
            { assertEquals(SeamRoomFactory.derivedPeerId(work, tag, loom), ids[work.persona.id], "the work persona's id, at the host") },
            { assertEquals(SeamRoomFactory.derivedPeerId(home, tag, loom), ids[home.persona.id], "the home persona's id, at the host") },
            { assertNotEquals(ids[work.persona.id], ids[home.persona.id], "two personas, two ids") },
        )
        asHome.leave()
        asWork.leave()
        host.leave()
    }

    /** One persona in two rooms: the hosts see two ids, so the rooms cannot tie it together by its id. */
    @Test
    fun onePersonaInTwoRoomsGetsDifferentIds() = runTest {
        val fabric = fabric()
        val hosts = hosting(fabric.serverLoom, 73)
        val work = hosts.host(Pattern("work"), admission = open)
        val home = hosts.host(Pattern("home"), admission = open)
        val store = fakeKeyStore(74)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(4)), personas)
        val loom = fabric.clientLoom(PeerId("bob"), Random(1L))
        val factory = joining(loom, store) { me }

        val inWork = factory.join(InMemoryTag("work"), memberName = "Bob")
        val inHome = factory.join(InMemoryTag("home"), memberName = "Bob")
        val atWork = work.roster.first { it.size == 1 }.single()
        val atHome = home.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(me.persona.id, atWork.persona, "rig: admitted to the first room as the persona") },
            { assertEquals(me.persona.id, atHome.persona, "rig: admitted to the second room as the persona") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, InMemoryTag("work"), loom), atWork.id) },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, InMemoryTag("home"), loom), atHome.id) },
            { assertNotEquals(atWork.id, atHome.id, "one persona, two rooms, two ids") },
        )
        inHome.leave()
        inWork.leave()
        home.leave()
        work.leave()
    }

    /** An id the caller passes is the one presented, whether the room acts as a persona or as the device. */
    @Test
    fun explicitPeerIdAlwaysWins() = runTest {
        val fabric = fabric()
        val hosts = hosting(fabric.serverLoom, 75)
        val personaRoom = hosts.host(Pattern("persona"), admission = open)
        val deviceRoom = hosts.host(Pattern("device"), admission = open)
        val store = fakeKeyStore(76)
        val personas = personasOn(store)
        var acting: ActAs = ActAs.Persona(personas.mint(Random(5)), personas)
        val factory = joining(fabric.clientLoom(PeerId("bob"), Random(1L)), store) { acting }

        val asPersona = factory.join(InMemoryTag("persona"), memberName = "Bob", peerId = PeerId("chosen-1"))
        acting = ActAs.Device
        val asDevice = factory.join(InMemoryTag("device"), memberName = "Bob", peerId = PeerId("chosen-2"))
        val atPersonaRoom = personaRoom.roster.first { it.size == 1 }.single()
        val atDeviceRoom = deviceRoom.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(PeerId("chosen-1"), asPersona.selfId, "a persona room presents the explicit id") },
            { assertEquals(PeerId("chosen-1"), atPersonaRoom.id, "and its host sees it") },
            { assertEquals(PeerId("chosen-2"), asDevice.selfId, "a device room presents the explicit id") },
            { assertEquals(PeerId("chosen-2"), atDeviceRoom.id, "and its host sees it") },
        )
        asDevice.leave()
        asPersona.leave()
        deviceRoom.leave()
        personaRoom.leave()
    }

    /** [sampleDerivedPeerId] joins as the id it read before the join, and the host sees that id. */
    @Test
    fun theSampleJoinsAsTheIdItReadFirst() = runTest {
        val fabric = fabric()
        val host = hosting(fabric.serverLoom, 86).host(Pattern("table"), admission = open)
        val store = fakeKeyStore(87)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(11)), personas)
        val loom = fabric.clientLoom(PeerId("bob"), Random(1L))
        val factory = joining(loom, store) { me }

        val joined = sampleDerivedPeerId(loom, factory, me, InMemoryTag("table"))
        val admitted = host.roster.first { it.size == 1 }.single()

        assertEquals(SeamRoomFactory.derivedPeerId(me, InMemoryTag("table"), loom), admitted.id)
        joined.leave()
        host.leave()
    }

    /** The device derives nothing: the room presents the id its loom was given. */
    @Test
    fun theDeviceKeepsItsLoomsOwnId() = runTest {
        val fabric = fabric()
        val host = hosting(fabric.serverLoom, 77).host(Pattern("table"), admission = open)
        val loom = fabric.clientLoom(PeerId("bob"), Random(1L))
        val factory = joining(loom, fakeKeyStore(78)) { ActAs.Device }

        val joined = factory.join(InMemoryTag("table"), memberName = "Bob")
        val admitted = host.roster.first { it.size == 1 }.single()

        assertAll(
            { assertNull(SeamRoomFactory.derivedPeerId(ActAs.Device, InMemoryTag("table"), loom), "the device derives no id") },
            { assertEquals(PeerId("bob"), joined.selfId, "the room presents the loom's own id") },
            { assertEquals(PeerId("bob"), admitted.id, "and its host sees it") },
        )
        joined.leave()
        host.leave()
    }

    /** The id is known before the join, from the tag alone, and is the one the joined room presents. */
    @Test
    fun derivedIdIsAvailableBeforeJoin() = runTest {
        val fabric = fabric()
        val host = hosting(fabric.serverLoom, 79).host(Pattern("table"), admission = open)
        val store = fakeKeyStore(80)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(6)), personas)
        val loom = fabric.clientLoom(PeerId("bob"), Random(1L))
        val factory = joining(loom, store) { me }
        val tag = InMemoryTag("table")

        val known = assertNotNull(SeamRoomFactory.derivedPeerId(me, tag, loom), "a persona derives an id before any weave")
        val joined = factory.join(tag, memberName = "Bob")
        val admitted = host.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(known, joined.selfId, "the room presents the id known before the join") },
            { assertEquals(known, admitted.id, "and its host sees it") },
        )
        joined.leave()
        host.leave()
    }

    /**
     * A host and an election lobby acting as a persona present the id the pattern derives. The host
     * runs on a flat [InMemoryLoom], which honours a chosen id; the lobby weaves its seam before the
     * election, so it presents the id whichever role the election gives it.
     */
    @Test
    fun hostAndLobbyPresentTheDerivedId() = runTest {
        val store = fakeKeyStore(81)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(7)), personas)
        val hostLoom = InMemoryLoom()
        val lobbyLoom = InMemoryLoom()
        val hostFactory = SeamHostRoomFactory(hostLoom, backgroundScope, clock, store, actAs = { me })
        val lobbyFactory = joining(lobbyLoom, store) { me }

        val hosted = hostFactory.host(Pattern("table"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val lobby = lobbyFactory.electLobby(Pattern("lobby"), priority = 0)

        assertAll(
            { assertEquals(SeamHostRoomFactory.derivedPeerId(me, Pattern("table"), hostLoom), hosted.selfId, "a host presents the derived id") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, Pattern("lobby"), lobbyLoom), lobby.selfId, "a lobby presents the derived id") },
            { assertTrue(hosted.selfId.value.startsWith("kp-"), "rig: the id is derived, not the loom's") },
        )
        lobby.leave()
        hosted.leave()
    }

    /**
     * Switching persona tears nothing down: the factory's one loom weaves the second persona's room
     * over a base of its own, and the first persona's base, its room and its link stay up.
     */
    @Test
    fun switchingPersonaDoesNotTearDownTheFabric() = runTest {
        val fabric = fabric()
        val hosts = hosting(fabric.serverLoom, 82)
        val workRoom = hosts.host(Pattern("work"), admission = open)
        val homeRoom = hosts.host(Pattern("home"), admission = open)
        val store = fakeKeyStore(83)
        val personas = personasOn(store)
        val work = ActAs.Persona(personas.mint(Random(8)), personas)
        val home = ActAs.Persona(personas.mint(Random(9)), personas)
        val bases = mutableListOf<Pair<PeerId?, Seam>>()
        val base = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam =
                fabric.clientSeam(rendezvous.selfId ?: PeerId("bob"), Random(bases.size.toLong())).also { bases += rendezvous.selfId to it }
        }
        val loom = MuxClientLoom(base, Rendezvous.New(Pattern("bob")), backgroundScope) { rv ->
            when (rv) {
                is Rendezvous.New -> rv.pattern.sessionName
                is Rendezvous.Existing -> rv.tag.sessionName
            }
        }
        var acting: ActAs = work
        val factory = joining(loom, store) { acting }

        val inWork = factory.join(InMemoryTag("work"), memberName = "Bob")
        workRoom.roster.first { it.size == 1 }
        acting = home
        val inHome = factory.join(InMemoryTag("home"), memberName = "Bob")
        homeRoom.roster.first { it.size == 1 }

        assertAll(
            {
                assertEquals(
                    listOf(SeamRoomFactory.derivedPeerId(work, InMemoryTag("work"), loom), SeamRoomFactory.derivedPeerId(home, InMemoryTag("home"), loom)),
                    bases.map { it.first },
                    "one base per persona, each woven as its persona's id",
                )
            },
            { assertEquals(SeamState.Woven, bases.first().second.state.value, "the first persona's link is still up") },
            { assertEquals(1, workRoom.roster.value.size, "the first persona is still in its room") },
        )
        inHome.leave()
        inWork.leave()
        homeRoom.leave()
        workRoom.leave()
    }

    /**
     * A caller that wants a keyed id under a label of its own, `<did:key>/<label>`, passes it to
     * [SeamRoomFactory.join], and the base link is woven as exactly that id, label included.
     *
     * The control pins what happens when it does not, over a loom that does not say its ids are
     * keyed: the base is woven as the plain derived `kp-` id. Over a loom that does, the derivation
     * keys the id itself (`aPersonaOnAKeyedLoomPresentsItsDerivedIdUnderItsKey`).
     */
    @Test
    fun keyedHubLabelStaysTheCallers() = runTest {
        val fabric = fabric()
        val hosts = hosting(fabric.serverLoom, 84)
        val keyedRoom = hosts.host(Pattern("keyed"), admission = open)
        val plainRoom = hosts.host(Pattern("plain"), admission = open)
        val store = fakeKeyStore(85)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(10)), personas)
        val woven = mutableListOf<PeerId?>()
        val base = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam =
                fabric.clientSeam(rendezvous.selfId ?: PeerId("bob"), Random(woven.size.toLong())).also { woven += rendezvous.selfId }
        }
        val loom = MuxClientLoom(base, Rendezvous.New(Pattern("bob")), backgroundScope) { rv ->
            when (rv) {
                is Rendezvous.New -> rv.pattern.sessionName
                is Rendezvous.Existing -> rv.tag.sessionName
            }
        }
        val factory = joining(loom, store) { me }
        val keyed = PeerId("${me.persona.key.id.value}/tab-1")

        val inKeyed = factory.join(InMemoryTag("keyed"), memberName = "Bob", peerId = keyed)
        keyedRoom.roster.first { it.size == 1 }
        val inPlain = factory.join(InMemoryTag("plain"), memberName = "Bob")
        plainRoom.roster.first { it.size == 1 }

        assertAll(
            { assertEquals(keyed, woven.first(), "the link is woven as the caller's keyed id") },
            { assertTrue(woven.first()?.value?.endsWith("/tab-1") == true, "with the caller's label") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, InMemoryTag("plain"), loom), woven.last(), "control: with no explicit id, the link is woven as the derived one") },
        )
        inPlain.leave()
        inKeyed.leave()
        plainRoom.leave()
        keyedRoom.leave()
    }

    /**
     * A persona joiner that loses its link resumes into the room as the id it joined as. The join keeps
     * the rendezvous it wove, chosen id and all, and weaves it again on the resume. Re-woven by its tag
     * alone, the room would ask [MuxClientLoom] for a channel under no chosen id: a new handle on
     * another base, which cannot heal the room's seam, so the window would end in
     * [MembershipEvent.HostLost].
     */
    @Test
    fun aPersonaJoinerResumesAsItsOwnId() = runTest {
        val fast = HeartbeatConfig(interval = 100.milliseconds, timeout = 200.milliseconds, reconnectWindow = 500.milliseconds)
        val fabric = fabric()
        val host = SeamHostRoomFactory(fabric.serverLoom, backgroundScope, clock, fakeKeyStore(88), actAs = { ActAs.Device }, heartbeatConfig = fast)
            .host(Pattern("table"), admission = open)
        val store = fakeKeyStore(89)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(12)), personas)
        val bases = mutableListOf<PeerId?>()
        val base = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam =
                fabric.clientSeam(rendezvous.selfId ?: PeerId("bob"), Random(bases.size.toLong())).also { bases += rendezvous.selfId }
        }
        val loom = MuxClientLoom(base, Rendezvous.New(Pattern("bob")), backgroundScope) { rv ->
            when (rv) {
                is Rendezvous.New -> rv.pattern.sessionName
                is Rendezvous.Existing -> rv.tag.sessionName
            }
        }
        val factory = SeamRoomFactory(loom, backgroundScope, clock, store, actAs = { me }, deviceId = { "the-phone" }, heartbeatConfig = fast)
        val tag = InMemoryTag("table")
        val derived = SeamRoomFactory.derivedPeerId(me, tag, loom)

        val joined = factory.join(tag, memberName = "Bob")
        host.roster.first { it.size == 1 }
        joined.roomId.first { it != null }
        val resumed = async { joined.events.filterIsInstance<MembershipEvent.Resumed>().first() }
        val hostLost = async { joined.events.filterIsInstance<MembershipEvent.HostLost>().first() }

        loom.closeBase()
        repeat(4) { testScheduler.advanceTimeBy(100L) }
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(listOf(derived, derived), bases, "rig: the base was woven twice, both times as the derived id") },
            { assertTrue(resumed.isCompleted, "the joiner resumes within the window") },
            { assertEquals(false, hostLost.isCompleted, "the window does not end in HostLost") },
            { assertEquals(derived, joined.selfId, "the room still presents the derived id") },
            { assertEquals(listOf(derived), host.roster.value.map { it.id }, "and the host still seats it under that id") },
        )
        resumed.cancel()
        hostLost.cancel()
        joined.leave()
        host.leave()
    }

    /**
     * Over a loom whose ids are keyed (#3954, 5c), a persona room presents its derived id as the label
     * under the persona's key: known before the join, woven as the base's id, and the id the host sees.
     * The control is the same persona over the same fabric through a loom that does not say so, which
     * presents the plain derived id.
     */
    @Test
    fun aPersonaOnAKeyedLoomPresentsItsDerivedIdUnderItsKey() = runTest {
        val fabric = fabric()
        val hosts = hosting(fabric.serverLoom, 91)
        val keyedRoom = hosts.host(Pattern("keyed"), admission = open)
        val plainRoom = hosts.host(Pattern("plain"), admission = open)
        val store = fakeKeyStore(92)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(13)), personas)
        val (base, keyedLoom) = keyedMux(fabric)
        val plainLoom = fabric.clientLoom(PeerId("bob-plain"), Random(1L))
        val tag = InMemoryTag("keyed")
        val known = SeamRoomFactory.derivedPeerId(me, tag, keyedLoom)
        val label = SeamRoomFactory.derivedPeerId(me, tag, plainLoom)

        val joined = joining(keyedLoom, store) { me }.join(tag, memberName = "Bob")
        val admitted = keyedRoom.roster.first { it.size == 1 }.single()
        val plain = joining(plainLoom, store) { me }.join(InMemoryTag("plain"), memberName = "Bob")
        val admittedPlain = plainRoom.roster.first { it.size == 1 }.single()

        assertAll(
            { assertTrue(keyedLoom.capability().keyedPeerIds, "rig: the mux passes on its base's keyed ids") },
            { assertEquals(listOf(known), base.woven, "rig: the base was woven once, as the keyed id") },
            { assertEquals(keyedId(me, label), known, "the derived id is the plain one as a label under the persona's key") },
            { assertEquals(known, joined.selfId, "the room presents it") },
            { assertEquals(known, admitted.id, "and its host sees it") },
            { assertEquals(me.persona.id, admitted.persona, "as the persona") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, InMemoryTag("plain"), plainLoom), admittedPlain.id, "control: a plain loom presents the plain id") },
            { assertTrue(admittedPlain.id.value.startsWith("kp-"), "control: which is not keyed, got ${admittedPlain.id}") },
        )
        plain.leave()
        joined.leave()
        plainRoom.leave()
        keyedRoom.leave()
    }

    /** An explicit id still wins over a loom whose ids are keyed: the base is woven as exactly it. */
    @Test
    fun anExplicitIdStillWinsOnAKeyedLoom() = runTest {
        val fabric = fabric()
        val room = hosting(fabric.serverLoom, 93).host(Pattern("table"), admission = open)
        val store = fakeKeyStore(94)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(14)), personas)
        val (base, loom) = keyedMux(fabric)
        val explicit = PeerId("${me.persona.key.id.value}/tab-1")

        val joined = joining(loom, store) { me }.join(InMemoryTag("table"), memberName = "Bob", peerId = explicit)
        val admitted = room.roster.first { it.size == 1 }.single()

        assertAll(
            { assertNotEquals(SeamRoomFactory.derivedPeerId(me, InMemoryTag("table"), loom), explicit, "rig: the explicit id is not the derived one") },
            { assertEquals(listOf<PeerId?>(explicit), base.woven, "the base is woven as the explicit id") },
            { assertEquals(explicit, joined.selfId, "the room presents it") },
            { assertEquals(explicit, admitted.id, "and its host sees it") },
        )
        joined.leave()
        room.leave()
    }

    /**
     * Over a keyed loom, one persona's two rooms share its key and differ in the label, and two
     * personas in one room differ in the key. Each id is the one its host sees.
     */
    @Test
    fun onAKeyedLoomRoomsDifferInTheLabelAndPersonasInTheKey() = runTest {
        val fabric = fabric()
        val hosts = hosting(fabric.serverLoom, 95)
        val work = hosts.host(Pattern("work"), admission = open)
        val home = hosts.host(Pattern("home"), admission = open)
        val store = fakeKeyStore(96)
        val personas = personasOn(store)
        val ada = ActAs.Persona(personas.mint(Random(15)), personas)
        val bea = ActAs.Persona(personas.mint(Random(16)), personas)
        val (base, loom) = keyedMux(fabric)
        var acting: ActAs = ada
        val factory = joining(loom, store) { acting }

        val adaAtWork = factory.join(InMemoryTag("work"), memberName = "Ada")
        val adaAtHome = factory.join(InMemoryTag("home"), memberName = "Ada")
        acting = bea
        val beaAtWork = factory.join(InMemoryTag("work"), memberName = "Bea")
        val atWork = work.roster.first { it.size == 2 }.associate { it.persona to it.id }
        val atHome = home.roster.first { it.size == 1 }.single()

        fun keyOf(id: PeerId?) = assertNotNull(id).value.substringBefore('/')
        fun labelOf(id: PeerId?) = assertNotNull(id).value.substringAfter('/')
        assertAll(
            { assertEquals(3, base.woven.size, "rig: one base per presented id") },
            { assertEquals(adaAtWork.selfId, atWork[ada.persona.id], "Ada at work, as her host sees her") },
            { assertEquals(adaAtHome.selfId, atHome.id, "Ada at home, as her host sees her") },
            { assertEquals(beaAtWork.selfId, atWork[bea.persona.id], "Bea at work, as her host sees her") },
            { assertEquals(ada.persona.key.id.value, keyOf(adaAtWork.selfId), "Ada's id is under her key") },
            { assertEquals(keyOf(adaAtWork.selfId), keyOf(adaAtHome.selfId), "one persona, two rooms, one key") },
            { assertNotEquals(labelOf(adaAtWork.selfId), labelOf(adaAtHome.selfId), "and two labels") },
            { assertNotEquals(keyOf(adaAtWork.selfId), keyOf(beaAtWork.selfId), "two personas, two keys") },
        )
        beaAtWork.leave()
        adaAtHome.leave()
        adaAtWork.leave()
        home.leave()
        work.leave()
    }

    /** The keyed form is as stable across a restart as the plain one it labels. */
    @Test
    fun theKeyedIdIsStableAcrossARestart() = runTest {
        val store = fakeKeyStore(97)
        val medium = InMemoryDurableStore()
        val before = personasOn(store, medium)
        val minted = before.mint(Random(17))
        val tag = InMemoryTag("table-7")
        val keyed = KeyedIdLoom(InMemoryLoom())
        val first = SeamRoomFactory.derivedPeerId(ActAs.Persona(minted, before), tag, keyed)

        val after = personasOn(store, medium)
        val reread = ActAs.Persona(after.personas().single { it.id == minted.id }, after)
        val second = SeamRoomFactory.derivedPeerId(reread, tag, keyed)

        assertAll(
            { assertEquals(keyedId(reread, SeamRoomFactory.derivedPeerId(reread, tag, InMemoryLoom())), second, "rig: keyed, under the persona's key") },
            { assertEquals(first, second, "the same persona in the same room after a restart") },
        )
    }
}
