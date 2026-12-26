@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * A joiner's Hello must reach a host that its seam lists only after the seam is Woven. A bonded seam is one: it lists a
 * peer once the two have greeted on a path, which takes a round trip more (#4518).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JoinerHelloToLateHostTest {
    @Test
    fun `the Hello goes to each peer that is listed after it was broadcast`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(SELF)
        val room = room(seam, SessionRole.Joiner)
        runCurrent()
        val broadcast = seam.broadcasts.filter(AdmitMessage::isAdmitFrame)
        seam.addPeer(OTHER_JOINER)
        runCurrent()
        seam.addPeer(HOST)
        runCurrent()
        val sent = seam.directed.filter { AdmitMessage.isAdmitFrame(it.second) }
        assertAll(
            { assertEquals(1, broadcast.size) },
            { assertEquals(listOf(OTHER_JOINER, HOST), sent.map { it.first }) },
            { assertEquals(setOf(broadcast.single().toList()), sent.map { it.second.toList() }.toSet(), "one Hello, not a new one for each") },
        )
        room.leave()
    }

    @Test
    fun `a peer that was listed already is told once`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(SELF, initialPeers = setOf(SELF, HOST))
        val room = room(seam, SessionRole.Joiner)
        runCurrent()
        assertEquals(emptyList(), seam.directed.filter { AdmitMessage.isAdmitFrame(it.second) })
        room.leave()
    }

    @Test
    fun `a joiner is admitted over two bonded paths as soon as the paths have greeted`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val paths = listOf(PlyId("a") to InMemoryLoom(), PlyId("b") to InMemoryLoom())
        fun loom() = CompositeLoom(paths, StandardTestDispatcher(testScheduler))
        val host = room(loom().host(Pattern("host")), SessionRole.Host)
        val joiner = room(loom().join(InMemoryTag("joiner")), SessionRole.Joiner)
        runCurrent()
        assertAll(
            { assertEquals(listOf(joiner.selfId), host.roster.value.map { it.id }) },
            { assertEquals(listOf(host.selfId), joiner.roster.value.map { it.id }) },
        )
    }

    /** The host is of an older build: its path lists it, and it answers in a language of its own. */
    @Test
    fun `a joiner whose host never greets back fails at its deadline`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val path = InMemoryLoom()
        path.host(Pattern("old host"))
        val seam = CompositeLoom(listOf(PlyId("a") to path), StandardTestDispatcher(testScheduler)).join(InMemoryTag("joiner"))
        val room = room(seam, SessionRole.Joiner)
        val failures = mutableListOf<MembershipEvent.AdmissionFailed>()
        backgroundScope.launch { room.events.collect { if (it is MembershipEvent.AdmissionFailed) failures += it } }
        advanceTimeBy(SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT)
        val before = failures.toList()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before) },
            { assertEquals(listOf<AdmissionFailure>(AdmissionFailure.TimedOut), failures.map { it.reason }) },
        )
    }

    private suspend fun TestScope.room(seam: Seam, role: SessionRole): SeamRoom = SeamRoom(
        seam = seam,
        role = role,
        roomId = RoomId("room").takeIf { role == SessionRole.Host },
        memberName = role.name,
        scope = backgroundScope,
        clock = { Instant.fromEpochMilliseconds(currentTime) },
        device = RoomDevice.of(fakeKeyStore(role.ordinal), actAs = ActAs.Device),
        heartbeatConfig = HeartbeatConfig(),
        admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()).takeIf { role == SessionRole.Host },
    ).also { it.start() }

    private companion object {
        val SELF = PeerId("joiner")
        val OTHER_JOINER = PeerId("other")
        val HOST = PeerId("host")
    }
}
