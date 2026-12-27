@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamReader
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.SessionRole
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

/**
 * `electLobby(pattern, priority)`: a higher priority wins the election, and equal priorities fall back
 * to the lowest peer id, so a key-derived peer id no longer decides who hosts. Each lobby tells every
 * peer its priority in a [LobbyMessage.Priority] frame, and a peer that never sends one, such as a
 * build older than the frame, counts as priority 0.
 */
class ElectionPriorityTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }

    /**
     * One lobby per entry of [priorities], woven in list order on one [InMemoryLoom], so lobby `i` has
     * peer id `peer-(i+1)` and the first lobby has the lowest id.
     */
    private suspend fun TestScope.lobbies(priorities: List<Int>): List<ElectionLobby> {
        val loom = InMemoryLoom()
        // `electLobby` weaves `New` on every peer, which a flat InMemoryLoom refuses twice, so every
        // lobby after the first weaves `Existing` in its place.
        val joinsExisting = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = loom.weave(Rendezvous.Existing(InMemoryTag("g")))
        }
        return priorities.mapIndexed { i, priority ->
            SeamRoomFactory(
                if (i == 0) loom else joinsExisting,
                backgroundScope,
                clock,
                fakeKeyStore(70 + i),
                actAs = { ActAs.Device },
                deviceId = { "device-$i" },
            ).electLobby(Pattern("g"), priority = priority)
        }
    }

    /**
     * Waits until every lobby sees every peer and has heard every peer's priority, lets the host flows
     * catch up, and returns each lobby's host. Asserts the rig reached that state, so a lobby that never
     * hears a priority fails here rather than passing on the id rule.
     */
    private suspend fun TestScope.settle(lobbies: List<ElectionLobby>): List<PeerId> {
        val everyone = lobbies.map { it.selfId }.toSet()
        lobbies.forEach { lobby ->
            lobby.peers.first { it == everyone }
            lobby.priorities.first { it.keys.containsAll(everyone) }
        }
        runCurrent()
        return lobbies.map { it.host.value }
    }

    @Test
    fun higherPriorityBecomesHost() = runTest {
        val lobbies = lobbies(listOf(0, 0, 1))
        val hosts = settle(lobbies)
        val winner = lobbies[2]

        val members = lobbies.filter { it !== winner }.map { lobby -> async { lobby.awaitRoom(memberName = lobby.selfId.value) } }
        val hostRoom = winner.start(memberName = "Host", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val memberRooms = members.map { (it.await() as ElectionOutcome.Adopted).room }
        hostRoom.roster.first { it.size == 2 }

        assertAll(
            { assertEquals(List(3) { winner.selfId }, hosts, "every lobby elects the one priority-1 peer, the highest id") },
            { assertEquals(SessionRole.Host, hostRoom.role.value) },
            { assertEquals(listOf(SessionRole.Joiner, SessionRole.Joiner), memberRooms.map { it.role.value }) },
        )
        memberRooms.forEach { it.leave() }
        hostRoom.leave()
    }

    @Test
    fun tieFallsBackToTodaysRule() = runTest {
        val allEqual = lobbies(listOf(2, 2, 2))
        val allEqualHosts = settle(allEqual)
        val twoTied = lobbies(listOf(0, 3, 3))
        val twoTiedHosts = settle(twoTied)

        assertAll(
            { assertEquals(List(3) { electHost(allEqual.map { it.selfId }.toSet()) }, allEqualHosts, "all equal: the lowest id, as before") },
            { assertEquals(List(3) { allEqual[0].selfId }, allEqualHosts) },
            { assertEquals(List(3) { twoTied[1].selfId }, twoTiedHosts, "two tied at the top: the lower id of those two") },
        )
        allEqual.forEach { it.leave() }
        twoTied.forEach { it.leave() }
    }

    @Test
    fun priorityIsIndependentOfPeerId() = runTest {
        // The one priority-1 lobby wins whether it holds the lowest, the middle or the highest id.
        val outcomes = (0 until 3).map { position ->
            val lobbies = lobbies(List(3) { if (it == position) 1 else 0 })
            val hosts = settle(lobbies)
            lobbies.forEach { it.leave() }
            hosts to lobbies[position].selfId
        }
        assertAll(*outcomes.map { (hosts, expected) -> { assertEquals(List(3) { expected }, hosts) } }.toTypedArray())
    }

    /**
     * Two peers tie at the top, in every order their announcements can arrive. Self holds the lowest id
     * and starts as host, since nobody has announced yet. Whatever the order, the lobby ends on the
     * lower id of the two tied peers, and once self has lost the host role no announcement gives it
     * back: an announcement can only raise a peer above the 0 it counted as.
     */
    @Test
    fun equalPrioritiesElectOneHostInEveryArrivalOrder() = runTest {
        val self = PeerId("peer-a")
        val announcements = listOf(PeerId("peer-b") to 4, PeerId("peer-c") to 0, PeerId("peer-d") to 4)
        val outcomes = permutations(announcements).map { order ->
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self) + announcements.map { it.first })
            val lobby = lobbyOver(seam, priority = 0)
            runCurrent()
            val seen = mutableListOf(lobby.host.value)
            order.forEach { (peer, priority) ->
                seam.deliver(peer, LobbyMessage.encode(LobbyMessage.Priority(priority)))
                runCurrent()
                seen += lobby.host.value
            }
            lobby.leave()
            order to seen
        }
        assertAll(
            { assertEquals(6, outcomes.size) },
            *outcomes.flatMap { (order, seen) ->
                val named = order.map { it.first.value }
                listOf<() -> Unit>(
                    { assertEquals(self, seen.first(), "self starts as host in order $named") },
                    { assertEquals(PeerId("peer-b"), seen.last(), "order $named") },
                    { assertEquals(false, self in seen.dropWhile { it == self }, "self became host again in order $named: $seen") },
                )
            }.toTypedArray(),
        )
    }

    /**
     * A peer that never announces, as a build without the frame never does, counts as priority 0: in a
     * room where every priority is 0 the new rule and the old one elect the same host.
     */
    @Test
    fun aPeerThatNeverAnnouncesCountsAsZero() = runTest {
        val self = PeerId("peer-b")
        val old = PeerId("peer-a")
        val atZero = lobbyOver(FakeSeam(selfId = self, initialPeers = setOf(self, old)), priority = 0)
        val atOne = lobbyOver(FakeSeam(selfId = self, initialPeers = setOf(self, old)), priority = 1)
        runCurrent()
        assertAll(
            { assertEquals(old, atZero.host.value, "both at 0: the lower id, which is the old peer's own answer") },
            { assertEquals(setOf(self), atZero.priorities.value.keys, "the old peer sent nothing") },
            { assertEquals(self, atOne.host.value, "a priority above 0 beats the silent peer") },
        )
        atZero.leave()
        atOne.leave()
    }

    /** A peer's first announcement stands: a second one with another value changes nothing. */
    @Test
    fun aPeersFirstAnnouncementStands() = runTest {
        val self = PeerId("peer-b")
        val other = PeerId("peer-c")
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, other))
        val lobby = lobbyOver(seam, priority = 1)
        seam.deliver(other, LobbyMessage.encode(LobbyMessage.Priority(5)))
        runCurrent()
        val first = lobby.host.value
        seam.deliver(other, LobbyMessage.encode(LobbyMessage.Priority(0)))
        runCurrent()
        assertAll(
            { assertEquals(other, first) },
            { assertEquals(other, lobby.host.value) },
            { assertEquals(5, lobby.priorities.value[other]) },
        )
        lobby.leave()
    }

    /**
     * A lobby tells each peer its priority when it first sees it, and once more when it first hears that
     * peer's, so a peer whose lobby was not yet listening when the first one went still learns it.
     */
    @Test
    fun answersAPeersFirstAnnouncementWithItsOwn() = runTest {
        val self = PeerId("peer-b")
        val other = PeerId("peer-c")
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, other))
        val lobby = lobbyOver(seam, priority = 3)
        fun sentToOther() = seam.directed.count { (to, bytes) -> to == other && LobbyMessage.decode(bytes) == LobbyMessage.Priority(3) }

        runCurrent()
        val onSight = sentToOther()
        seam.deliver(other, LobbyMessage.encode(LobbyMessage.Priority(0)))
        runCurrent()
        val afterFirst = sentToOther()
        seam.deliver(other, LobbyMessage.encode(LobbyMessage.Priority(0)))
        runCurrent()
        val afterSecond = sentToOther()
        assertAll(
            { assertEquals(1, onSight, "sent when the peer was first seen") },
            { assertEquals(2, afterFirst, "and again in answer to its first announcement") },
            { assertEquals(2, afterSecond, "but not in answer to a repeat") },
        )
        lobby.leave()
    }

    /**
     * A peer that leaves and comes back under the same id, as a relaunched app does once peer ids are
     * derived, is a new lobby with a new priority. A forgets the old one when it leaves, tells it its own
     * priority again when it returns, answers its new first announcement, and both lobbies elect the one
     * host. Wired by hand: A's frames to B are delivered to B's new lobby, and B's to A.
     */
    @Test
    fun aPeerThatLeavesAndReturnsIsHeardAgain() = runTest {
        val a = PeerId("peer-a")
        val b = PeerId("peer-b")
        val seamA = FakeSeam(selfId = a, initialPeers = setOf(a, b))
        val lobbyA = lobbyOver(seamA, priority = 1)
        runCurrent()
        seamA.deliver(b, LobbyMessage.encode(LobbyMessage.Priority(0)))
        runCurrent()
        val hostBefore = lobbyA.host.value

        seamA.removePeer(b)
        runCurrent()
        val heardWhileGone = lobbyA.priorities.value
        val sentBeforeReturn = seamA.directed.size
        seamA.addPeer(b)
        runCurrent()
        fun aToB(from: Int) = seamA.directed.drop(from).filter { (to, bytes) -> to == b && LobbyMessage.decode(bytes) == LobbyMessage.Priority(1) }
        val toldOnReturn = aToB(sentBeforeReturn).size

        // B relaunches under the same id, now asking to host.
        val seamB = FakeSeam(selfId = b, initialPeers = setOf(a, b))
        val lobbyB = lobbyOver(seamB, priority = 5)
        runCurrent()
        var relayedFromA = sentBeforeReturn
        var relayedFromB = 0
        repeat(4) {
            seamA.directed.drop(relayedFromA).also { relayedFromA += it.size }
                .filter { it.first == b }.forEach { (_, bytes) -> seamB.deliver(a, bytes) }
            seamB.directed.drop(relayedFromB).also { relayedFromB += it.size }
                .filter { it.first == a }.forEach { (_, bytes) -> seamA.deliver(b, bytes) }
            runCurrent()
        }

        assertAll(
            { assertEquals(a, hostBefore, "rig: A outranked B's first lobby") },
            { assertEquals(setOf(a), heardWhileGone.keys, "B's old priority is forgotten when it leaves") },
            { assertEquals(1, toldOnReturn, "A tells the returning B its priority on sight") },
            { assertEquals(2, aToB(sentBeforeReturn).size, "and answers B's new first announcement once") },
            { assertEquals(5, lobbyA.priorities.value[b], "A holds B's new priority") },
            { assertEquals(1, lobbyB.priorities.value[a], "B heard A's") },
            { assertEquals(listOf(b, b), listOf(lobbyA.host.value, lobbyB.host.value), "one host, the new B") },
        )
        lobbyA.leave()
        lobbyB.leave()
    }

    /** A negative priority is refused before anything is woven, since a silent peer counts as 0. */
    @Test
    fun negativePriorityIsRefused() = runTest {
        var weaves = 0
        val loom = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam {
                weaves++
                return InMemoryLoom().weave(rendezvous)
            }
        }
        val factory = SeamRoomFactory(loom, backgroundScope, clock, fakeKeyStore(80), actAs = { ActAs.Device }, deviceId = { "device" })
        assertFailsWith<IllegalArgumentException> { factory.electLobby(Pattern("g"), priority = -1) }
        assertEquals(0, weaves)
    }

    /** The two samples do what their KDoc says: the tablet hosts, and the lobby on mains power hosts. */
    @Test
    fun samplesElectThePeerThatAskedToHost() = runTest {
        val loom = InMemoryLoom()
        val joinsExisting = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = loom.weave(Rendezvous.Existing(InMemoryTag("table-7")))
        }
        fun factory(weaving: Loom, device: Int) =
            SeamRoomFactory(weaving, backgroundScope, clock, fakeKeyStore(85 + device), actAs = { ActAs.Device }, deviceId = { "device-$device" })
        val onBattery = electLobbyWithPrioritySample(factory(loom, 0), onMains = false)
        val onMains = electLobbyWithPrioritySample(factory(joinsExisting, 1), onMains = true)
        val hosts = settle(listOf(onBattery, onMains))
        assertAll(
            { assertEquals(PeerId("tablet"), electHostWithPrioritySample()) },
            { assertEquals(listOf(onMains.selfId, onMains.selfId), hosts, "the higher id on mains power hosts") },
            { assertEquals(true, onMains.selfId.value > onBattery.selfId.value, "rig: the id rule alone would pick the other") },
        )
        onBattery.leave()
        onMains.leave()
    }

    private fun TestScope.lobbyOver(seam: Seam, priority: Int) =
        SeamElectionLobby(
            reader = SeamReader(seam, backgroundScope),
            factory = SeamRoomFactory(InMemoryLoom(), backgroundScope, clock, fakeKeyStore(90), actAs = { ActAs.Device }, deviceId = { "device" }),
            scope = backgroundScope,
            clock = clock,
            roomKey = null,
            actAs = ActAs.Device,
            priority = priority,
        )

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) {
            listOf(items)
        } else {
            items.indices.flatMap { i -> permutations(items - items[i]).map { listOf(items[i]) + it } }
        }
}
