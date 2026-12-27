@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Two processes of one device, such as two browser tabs on one origin, share one `DeviceKeyStore`, so
 * acting as one persona they hold one key. Each factory is built with its own instance name, and each
 * room it makes presents its own id: one room, two members, neither taking the other's seat (#4256).
 * A process that comes back with the same instance name presents the same id.
 *
 * "Two members" is read at the host, by id, with the persona each was admitted as. "Neither taking
 * the other's seat" is read at each tab: no `Left` with [LeaveReason.Superseded] reaches either.
 */
class PersonaInstanceTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
    private val tag = InMemoryTag(ROOM)

    private fun TestScope.process(loom: Loom, store: DeviceKeyStore, actAs: ActAs, instance: String?) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = { actAs }, deviceId = { "the-phone" }, instance = instance)

    private suspend fun TestScope.hosting(loom: Loom) =
        SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(1), actAs = { ActAs.Device }).host(Pattern(ROOM), admission = open)

    private suspend fun personasOn(store: DeviceKeyStore, medium: DurableStore = InMemoryDurableStore()): PersonaStore =
        PersonaStore.open(medium, store, store.keyScheme)

    private fun TestScope.fabric(): InMemoryRoomFabric {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        return InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
    }

    /** Every `Left(self, Superseded)` [room] hears from now on. */
    private fun TestScope.supersessions(room: Room): List<MembershipEvent.Left> {
        val heard = mutableListOf<MembershipEvent.Left>()
        backgroundScope.launch {
            room.events.collect { event -> if (event is MembershipEvent.Left && event.reason is LeaveReason.Superseded) heard += event }
        }
        return heard
    }

    /** Ten virtual seconds in small steps: past every admission, under the default heartbeat. */
    private fun TestScope.pump() {
        repeat(200) {
            runCurrent()
            advanceTimeBy(50.milliseconds)
        }
        runCurrent()
    }

    /** On the flat in-memory loom: two tabs, one persona, two members. */
    @Test
    fun twoTabsAsOnePersonaAreTwoMembersOnTheInMemoryLoom() = runTest {
        val loom = InMemoryLoom()
        val host = hosting(loom)
        val store = fakeKeyStore(2)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(7)), personas)

        val tab1 = process(loom, store, me, "tab-1").join(tag)
        val superseded1 = supersessions(tab1)
        val tab2 = process(loom, store, me, "tab-2").join(tag)
        val superseded2 = supersessions(tab2)
        pump()
        val roster = host.roster.value

        assertAll(
            { assertEquals(setOf(tab1.selfId, tab2.selfId), roster.map { it.id }.toSet(), "the host holds both tabs") },
            { assertNotEquals(tab1.selfId, tab2.selfId, "two instances, two ids") },
            { assertEquals(listOf(me.persona.id, me.persona.id), roster.map { it.persona }, "rig: both admitted as the one persona") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, tag, loom, "tab-1"), tab1.selfId, "tab 1's id is the one derived for its instance") },
            { assertEquals(emptyList<MembershipEvent.Left>(), superseded1, "tab 1 is not superseded") },
            { assertEquals(emptyList<MembershipEvent.Left>(), superseded2, "tab 2 is not superseded") },
        )
        tab2.leave()
        tab1.leave()
        host.leave()
    }

    /**
     * Through a hub: a server-hosted room each tab reaches over its own connection, as each tab of a
     * browser opens its own socket.
     */
    @Test
    fun twoTabsAsOnePersonaAreTwoMembersOnAHub() = runTest {
        val fabric = fabric()
        val host = hosting(fabric.serverLoom)
        val store = fakeKeyStore(3)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(8)), personas)

        val tab1 = process(fabric.clientLoom(PeerId("socket-1"), Random(1L)), store, me, "tab-1").join(tag)
        val superseded1 = supersessions(tab1)
        val tab2 = process(fabric.clientLoom(PeerId("socket-2"), Random(2L)), store, me, "tab-2").join(tag)
        val superseded2 = supersessions(tab2)
        pump()
        val roster = host.roster.value

        assertAll(
            { assertEquals(setOf(tab1.selfId, tab2.selfId), roster.map { it.id }.toSet(), "the host holds both tabs") },
            { assertNotEquals(tab1.selfId, tab2.selfId, "two instances, two ids") },
            { assertEquals(listOf(me.persona.id, me.persona.id), roster.map { it.persona }, "rig: both admitted as the one persona") },
            { assertEquals(emptyList<MembershipEvent.Left>(), superseded1, "tab 1 is not superseded") },
            { assertEquals(emptyList<MembershipEvent.Left>(), superseded2, "tab 2 is not superseded") },
        )
        tab2.leave()
        tab1.leave()
        host.leave()
    }

    /** The control the issue reports: acting as the device, two tabs were already two members. */
    @Test
    fun twoTabsAsTheDeviceAreTwoMembers() = runTest {
        val loom = InMemoryLoom()
        val host = hosting(loom)
        val store = fakeKeyStore(4)

        val tab1 = process(loom, store, ActAs.Device, instance = null).join(tag)
        val tab2 = process(loom, store, ActAs.Device, instance = null).join(tag)
        pump()

        assertAll(
            { assertEquals(setOf(tab1.selfId, tab2.selfId), host.roster.value.map { it.id }.toSet(), "the host holds both tabs") },
            { assertNotEquals(tab1.selfId, tab2.selfId, "the loom gives each its own id") },
        )
        tab2.leave()
        tab1.leave()
        host.leave()
    }

    /**
     * A process that leaves and comes back, its persona store opened again from the same medium and
     * its factory given the same instance, presents the same id: a reloaded tab keeps its seat's id.
     */
    @Test
    fun aRestartedProcessWithTheSameInstanceKeepsItsId() = runTest {
        val fabric = fabric()
        val host = hosting(fabric.serverLoom)
        val store = fakeKeyStore(5)
        val medium = InMemoryDurableStore()
        val before = personasOn(store, medium)
        val minted = before.mint(Random(9))

        val first = process(fabric.clientLoom(PeerId("socket-1"), Random(1L)), store, ActAs.Persona(minted, before), "tab-1").join(tag)
        pump()
        val admittedFirst = host.roster.value.map { it.id }
        first.leave()
        pump()

        val after = personasOn(store, medium)
        val reread = ActAs.Persona(after.personas().single { it.id == minted.id }, after)
        val secondLoom = fabric.clientLoom(PeerId("socket-2"), Random(2L))
        val second = process(secondLoom, store, reread, "tab-1").join(tag)
        pump()
        val admittedSecond = host.roster.value.map { it.id }

        assertAll(
            { assertEquals(listOf(first.selfId), admittedFirst, "rig: the first process was admitted") },
            { assertEquals(first.selfId, second.selfId, "the same instance after a restart, the same id") },
            { assertEquals(listOf(second.selfId), admittedSecond, "and the host holds it") },
            { assertEquals(SeamRoomFactory.derivedPeerId(reread, tag, secondLoom, "tab-1"), second.selfId, "the id known before the join") },
            {
                assertNotEquals(
                    SeamRoomFactory.derivedPeerId(reread, tag, secondLoom),
                    second.selfId,
                    "not the id a factory with no instance derives",
                )
            },
        )
        second.leave()
        host.leave()
    }

    /** [sampleTabInstance], run in two tabs of one store, puts two members in one room. */
    @Test
    fun theSampleJoinsTwoTabsAsTwoMembers() = runTest {
        val fabric = fabric()
        val host = hosting(fabric.serverLoom)
        val store = fakeKeyStore(8)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(11)), personas)

        val tab1 = sampleTabInstance(fabric.clientLoom(PeerId("socket-1"), Random(1L)), backgroundScope, clock, store, me, "tab-1", tag)
        val tab2 = sampleTabInstance(fabric.clientLoom(PeerId("socket-2"), Random(2L)), backgroundScope, clock, store, me, "tab-2", tag)
        pump()

        assertAll(
            { assertNotEquals(tab1.selfId, tab2.selfId, "two tabs, two ids") },
            { assertEquals(setOf(tab1.selfId, tab2.selfId), host.roster.value.map { it.id }.toSet(), "the host holds both") },
        )
        tab2.leave()
        tab1.leave()
        host.leave()
    }

    /**
     * An election lobby weaves as the id the factory's instance derives for its pattern, so two tabs
     * of one persona weave two seams on one in-memory loom, which refuses two live seams under one id.
     * The flat loom also refuses a second `New`, so the second tab's weave reaches it as `Existing`,
     * keeping the id it chose.
     */
    @Test
    fun twoTabsElectALobbyAsTwoIds() = runTest {
        val loom = InMemoryLoom()
        val joinsExisting = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = loom.weave(Rendezvous.Existing(InMemoryTag(ROOM), rendezvous.selfId))
        }
        val store = fakeKeyStore(9)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(12)), personas)
        val pattern = Pattern(ROOM)

        val lobby1 = process(loom, store, me, "tab-1").electLobby(pattern, priority = 0)
        val lobby2 = process(joinsExisting, store, me, "tab-2").electLobby(pattern, priority = 0)

        assertAll(
            { assertNotEquals(lobby1.selfId, lobby2.selfId, "two instances, two ids") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, pattern, loom, "tab-1"), lobby1.selfId, "tab 1 weaves as its instance's id") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, pattern, loom, "tab-2"), lobby2.selfId, "tab 2 weaves as its own") },
        )
        lobby2.leave()
        lobby1.leave()
    }

    /** A room a factory hosts presents the id its instance derives for the pattern, not the default's. */
    @Test
    fun aHostedRoomPresentsItsInstancesId() = runTest {
        val loom = InMemoryLoom()
        val store = fakeKeyStore(10)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(13)), personas)
        val pattern = Pattern(ROOM)

        val hosted = process(loom, store, me, "tab-1").host(pattern, admission = open)

        assertAll(
            { assertEquals(SeamRoomFactory.derivedPeerId(me, pattern, loom, "tab-1"), hosted.selfId, "the instance's id") },
            { assertNotEquals(SeamRoomFactory.derivedPeerId(me, pattern, loom), hosted.selfId, "not the id with no instance") },
        )
        hosted.leave()
    }

    /**
     * A tab that dies, its link dropped with no goodbye, and is reloaded with the same instance before
     * the reconnect window closes comes back to its held seat: the host hears `Resumed`, and no fresh
     * `Joined` or `Left` for it.
     */
    @Test
    fun aReloadedTabWithTheSameInstanceResumesItsHeldSeat() = runTest {
        val fabric = fabric()
        val config = HeartbeatConfig(interval = 100.milliseconds, timeout = 200.milliseconds, reconnectWindow = 2_000.milliseconds)
        val host = SeamHostRoomFactory(fabric.serverLoom, backgroundScope, clock, fakeKeyStore(1), actAs = { ActAs.Device }, heartbeatConfig = config)
            .host(Pattern(ROOM), admission = open)
        val heard = mutableListOf<MembershipEvent>()
        backgroundScope.launch { host.events.collect { heard += it } }
        val store = fakeKeyStore(11)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(14)), personas)

        // A tab: its own socket and its own scope, which dying cancels.
        var seed = 1L
        fun tab(scope: CoroutineScope): Pair<MuxClientLoom, SeamRoomFactory> {
            val base = object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam = fabric.clientSeam(rendezvous.selfId ?: PeerId("tab"), Random(seed++))
            }
            val mux = MuxClientLoom(base, Rendezvous.New(Pattern("base")), scope) { rv ->
                when (rv) {
                    is Rendezvous.New -> rv.pattern.sessionName
                    is Rendezvous.Existing -> rv.tag.sessionName
                }
            }
            return mux to SeamRoomFactory(mux, scope, clock, store, actAs = { me }, deviceId = { "the-phone" }, heartbeatConfig = config, instance = "tab-1")
        }

        val firstLife = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val (firstMux, firstFactory) = tab(firstLife)
        val first = firstFactory.join(tag)
        pump()
        val admitted = host.roster.value.map { it.id }

        firstLife.cancel()
        firstMux.closeBase()
        repeat(10) {
            runCurrent()
            advanceTimeBy(50.milliseconds)
        }
        val partitioned = heard.filterIsInstance<MembershipEvent.Partitioned>().map { it.peerId }
        val heardBeforeReload = heard.size

        val (_, secondFactory) = tab(backgroundScope)
        val second = secondFactory.join(tag)
        pump()
        val afterReload = heard.drop(heardBeforeReload)

        assertAll(
            { assertEquals(listOf(first.selfId), admitted, "rig: the first life was admitted") },
            { assertEquals(listOf(first.selfId), partitioned, "rig: the host held its seat partitioned") },
            { assertEquals(first.selfId, second.selfId, "the reload presents the same id") },
            { assertEquals(listOf(MembershipEvent.Resumed(first.selfId)), afterReload.filterIsInstance<MembershipEvent.Resumed>(), "the host restores the seat") },
            { assertEquals(emptyList<MembershipEvent.Joined>(), afterReload.filterIsInstance<MembershipEvent.Joined>(), "no fresh Joined") },
            { assertEquals(emptyList<MembershipEvent.Left>(), heard.filterIsInstance<MembershipEvent.Left>(), "and no Left") },
            { assertEquals(listOf(first.selfId), host.roster.value.map { it.id }, "one member, the tab") },
        )
        second.leave()
        host.leave()
    }

    /** A factory with no instance derives the id it derived before instances existed. */
    @Test
    fun noInstanceDerivesTheIdFromBeforeInstances() = runTest {
        val store = fakeKeyStore(6)
        val personas = personasOn(store)
        val me = ActAs.Persona(personas.mint(Random(10)), personas)
        val loom = InMemoryLoom()

        val joined = process(loom, store, me, instance = null).join(tag)

        assertAll(
            { assertTrue(joined.selfId.value.startsWith("kp-"), "rig: a persona derives, got ${joined.selfId}") },
            { assertEquals(SeamRoomFactory.derivedPeerId(me, tag, loom), joined.selfId) },
            { assertEquals(PeerIdDerivation.of(me, tag, loom, null), joined.selfId) },
        )
        joined.leave()
    }

    /** An empty name is refused when the factory is built: a caller that means none passes `null`. */
    @Test
    fun anEmptyInstanceIsRefusedAtConstruction() = runTest {
        val failure = assertFailsWith<IllegalArgumentException> { process(InMemoryLoom(), fakeKeyStore(7), ActAs.Device, instance = "") }
        assertTrue("instance" in failure.message.orEmpty(), "names the parameter: ${failure.message}")
    }

    private companion object {
        const val ROOM = "two-tabs"
    }
}
