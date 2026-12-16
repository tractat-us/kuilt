@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.election.ElectionOutcome
import us.tractat.kuilt.session.election.SeamElectionLobby
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Instant

/**
 * A joiner's device id reaches the host (#3208), and it comes from the factory, not the call (#3868).
 * A [SeamRoomFactory] that joins takes a required provider, which it reads once at each join, joiner
 * adopt and lobby `awaitRoom`, so every join names its device and an app whose id changes sends the
 * current one. A host sends no `Hello`, so hosting never reads it, and a [SeamHostRoomFactory] has
 * none to read.
 */
class JoinDeviceIdTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    /** A device-id provider that counts its reads, so a test can say when it was consulted. */
    private class CountingId(var current: String) {
        var reads = 0
            private set
        val provider: () -> String = { reads++; current }
    }

    private fun TestScope.factory(loom: Loom, device: Int, id: CountingId) =
        SeamRoomFactory(loom, backgroundScope, clock, fakeKeyStore(device), actAs = { ActAs.Device }, deviceId = id.provider)

    /**
     * The id changes between two joins from one factory, as an account wipe would change it, and the
     * host records the id the provider gave at each join. The two joins go to two rooms, because one
     * device joining one room twice would take back its own seat, which keeps the identity it was first
     * admitted with. The rooms sit on [InMemoryRoomFabric], since a flat `InMemoryLoom` cannot hold two.
     * Only the id changes here, not the key, so this is a rotated id and not a whole wipe: the wipe is
     * [lobbyMemberJoinsWithTheIdAndKeyItReadTogether].
     */
    @Test
    fun eachJoinSendsTheIdTheProviderGivesAtThatJoin() = runTest {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        val fabric = InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
        val hosting = SeamHostRoomFactory(fabric.serverLoom, backgroundScope, clock, fakeKeyStore(0), actAs = { ActAs.Device })
        val first = hosting.host(Pattern("first"), admission = open)
        val second = hosting.host(Pattern("second"), admission = open)
        val id = CountingId("before-wipe")
        val joiner = factory(fabric.clientLoom(PeerId("bob"), Random(1L)), device = 1, id)

        val firstRoom = joiner.join(InMemoryTag("first"), memberName = "Bob")
        val onFirst = first.roster.first { it.size == 1 }.single()
        val readsAfterFirstJoin = id.reads
        id.current = "after-wipe"
        val secondRoom = joiner.join(InMemoryTag("second"), memberName = "Bob")
        val onSecond = second.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(1, readsAfterFirstJoin, "rig: the first join read the provider once") },
            { assertEquals(2, id.reads, "rig: the second join read it again") },
            { assertNotEquals(first.roomId.value, second.roomId.value, "rig: two rooms, two admissions") },
            { assertEquals("before-wipe", onFirst.identity.deviceId) },
            { assertEquals("after-wipe", onSecond.identity.deviceId) },
        )
        secondRoom.leave()
        firstRoom.leave()
        second.leave()
        first.leave()
    }

    @Test
    fun adoptedJoinerSendsTheProvidersId() = runTest {
        val loom = InMemoryLoom()
        val hostSeam = loom.weave(Rendezvous.New(Pattern("s")))
        val joinerSeam = loom.weave(Rendezvous.Existing(InMemoryTag("s")))
        // Two devices, so two factories: one store would make the host and the joiner one device.
        val hostId = CountingId("host-phone")
        val joinerId = CountingId("bob-phone")

        val hostRoom = factory(loom, device = 3, hostId).adopt(hostSeam, AdoptRole.Host(open), memberName = "Alice")
        val joinerRoom = factory(loom, device = 4, joinerId).adopt(joinerSeam, AdoptRole.Joiner, memberName = "Bob")

        val admitted = hostRoom.roster.first { it.size == 1 }.single()
        assertAll(
            { assertEquals(joinerRoom.selfId, admitted.id, "rig: the host admitted the adopted joiner") },
            { assertEquals("bob-phone", admitted.identity.deviceId) },
            { assertEquals(1, joinerId.reads, "the joiner adopt read its provider once") },
            { assertEquals(0, hostId.reads, "a host adopt sends no Hello, so it never reads its provider") },
        )
        joinerRoom.leave()
        hostRoom.leave()
    }

    /**
     * A joiner that reaches its room through the election lobby sends its id too (#3271). The lobby
     * reads it when `awaitRoom` is called, and the elected host, which sends no `Hello`, never does.
     */
    @Test
    fun lobbyMemberSendsTheProvidersIdAndTheHostReadsNone() = runTest {
        val loom = InMemoryLoom()
        val ids = mapOf(5 to CountingId("phone-5"), 6 to CountingId("phone-6"))
        // Two devices, two factories, two lobbies over one mesh. `electLobby` weaves `New` on every
        // peer, which a flat InMemoryLoom refuses twice, so the second peer weaves `Existing`.
        fun lobby(seam: Seam, device: Int) = SeamElectionLobby(
            reader = SeamReader(seam, backgroundScope),
            factory = factory(loom, device, ids.getValue(device)),
            scope = backgroundScope,
            clock = clock,
            roomKey = null,
            actAs = ActAs.Device,
            priority = 0,
        )
        val lobbies = mapOf(
            5 to lobby(loom.weave(Rendezvous.New(Pattern("lobby"))), device = 5),
            6 to lobby(loom.weave(Rendezvous.Existing(InMemoryTag("lobby"))), device = 6),
        )
        val elected = lobbies.getValue(5).host.first { lobbies.getValue(5).peers.value.size == 2 }
        lobbies.getValue(6).host.first { lobbies.getValue(6).peers.value.size == 2 }
        val (hostDevice, hostLobby) = lobbies.entries.single { it.value.selfId == elected }
        val (memberDevice, memberLobby) = lobbies.entries.single { it.value.selfId != elected }

        val memberOutcome = async { memberLobby.awaitRoom(memberName = "Bob") }
        val hostRoom = hostLobby.start(memberName = "Alice", admission = open)
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room

        // The rig: the host admitted exactly the one lobby joiner, so its Hello reached the host.
        val admitted = hostRoom.roster.first { it.size == 1 }.single()
        assertAll(
            { assertEquals(memberLobby.selfId, admitted.id, "rig: the host admitted the lobby member") },
            { assertEquals("phone-$memberDevice", admitted.identity.deviceId) },
            { assertEquals(1, ids.getValue(memberDevice).reads, "awaitRoom read the member's provider once") },
            { assertEquals(0, ids.getValue(hostDevice).reads, "start never reads the host's provider") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    /**
     * A wipe — the store forgets its key and the app mints a new id — while a member waits in the lobby
     * does not pair the old id with the new key. `awaitRoom` reads the id and the key together when it
     * is called, so the room it adopts after the election joins as the device it was then: the host
     * records the pre-wipe id against the pre-wipe key.
     */
    @Test
    fun lobbyMemberJoinsWithTheIdAndKeyItReadTogether() = runTest {
        val loom = InMemoryLoom()
        val stores = mapOf(10 to fakeKeyStore(10), 11 to fakeKeyStore(11))
        val ids = mapOf(10 to CountingId("before-wipe"), 11 to CountingId("before-wipe"))
        fun lobby(seam: Seam, device: Int) = SeamElectionLobby(
            reader = SeamReader(seam, backgroundScope),
            factory = SeamRoomFactory(loom, backgroundScope, clock, stores.getValue(device), actAs = { ActAs.Device }, deviceId = ids.getValue(device).provider),
            scope = backgroundScope,
            clock = clock,
            roomKey = null,
            actAs = ActAs.Device,
            priority = 0,
        )
        val lobbies = mapOf(
            10 to lobby(loom.weave(Rendezvous.New(Pattern("wipe"))), device = 10),
            11 to lobby(loom.weave(Rendezvous.Existing(InMemoryTag("wipe"))), device = 11),
        )
        val elected = lobbies.getValue(10).host.first { lobbies.getValue(10).peers.value.size == 2 }
        lobbies.getValue(11).host.first { lobbies.getValue(11).peers.value.size == 2 }
        val hostLobby = lobbies.values.single { it.selfId == elected }
        val (memberDevice, memberLobby) = lobbies.entries.single { it.value.selfId != elected }
        val memberStore = stores.getValue(memberDevice)
        val memberId = ids.getValue(memberDevice)
        val keyBeforeWipe = memberStore.deviceKey().id

        val memberOutcome = async { memberLobby.awaitRoom(memberName = "Bob") }
        testScheduler.runCurrent()
        val readsBeforeWipe = memberId.reads
        memberStore.forget()
        memberId.current = "after-wipe"
        val keyAfterWipe = memberStore.deviceKey().id
        val hostRoom = hostLobby.start(memberName = "Alice", admission = open)
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room

        val admitted = hostRoom.roster.first { it.size == 1 }.single()
        assertAll(
            { assertEquals(1, readsBeforeWipe, "rig: awaitRoom read the id before the wipe") },
            { assertNotEquals(keyBeforeWipe, keyAfterWipe, "rig: the wipe gave the store a new key") },
            { assertEquals(memberLobby.selfId, admitted.id, "rig: the host admitted the lobby member") },
            { assertEquals("before-wipe", admitted.identity.deviceId) },
            { assertEquals(keyBeforeWipe, admitted.key, "the key read beside that id, not the one after the wipe") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    /**
     * A [SeamHostRoomFactory] — the host-only factory, with no device id — admits joiners, and records
     * the id each one's own factory sent.
     */
    @Test
    fun aHostOnlyFactoryAdmitsJoiners() = runTest {
        val loom = InMemoryLoom()
        val host = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(7), actAs = { ActAs.Device }).host(Pattern("relay"), memberName = "Relay", admission = open)
        val bob = factory(loom, device = 8, CountingId("bob-phone")).join(InMemoryTag("relay"), memberName = "Bob")
        val carol = factory(loom, device = 9, CountingId("carol-phone")).join(InMemoryTag("relay"), memberName = "Carol")

        val roster = host.roster.first { it.size == 2 }.associateBy { it.id }
        assertAll(
            { assertEquals(SessionRole.Host, host.role.value, "rig: the host-only factory's room hosts") },
            { assertEquals(setOf(bob.selfId, carol.selfId), roster.keys, "both joiners are admitted") },
            { assertEquals("bob-phone", roster.getValue(bob.selfId).identity.deviceId) },
            { assertEquals("carol-phone", roster.getValue(carol.selfId).identity.deviceId) },
        )
        carol.leave()
        bob.leave()
        host.leave()
    }
}
