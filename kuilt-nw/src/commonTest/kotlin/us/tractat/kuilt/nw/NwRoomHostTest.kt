@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission

class NwRoomHostTest {
    private companion object {
        const val CODE = "kitchen-code"
        const val SERVICE_TYPE = "_kuilt._tcp"
    }

    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    /**
     * #4086: a joiner's [NwTag] names the session's code as its room, and a host that declares no
     * room signs no target, so the joiner refuses it and times out. The host refuses that
     * [Pattern] when it is built instead.
     */
    @Test
    fun `a host whose Pattern carries no room key is refused at construction`() {
        val refused = assertFailsWith<IllegalArgumentException> {
            NwRoomHost(InMemoryLoom(), Pattern("game"), fakeKeyStore(0), actAs = { ActAs.Device }, admission = open)
        }
        assertTrue(refused.message.orEmpty().contains("Pattern.roomKey"), "the refusal names the field to set: ${refused.message}")
    }

    /**
     * The usage the refusal above steers to: a joiner with an [NwTag] carrying the code is admitted by a
     * host whose [Pattern.roomKey] is that code, over [NwLoom].
     */
    @Test
    fun `a joiner with an NwTag is admitted by a host whose Pattern carries the code`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            fun nwLoom(i: Int) = NwLoom(FakeNwApi(radio, deviceId = "dev-$i", serviceName = "dev-$i"), serviceType = SERVICE_TYPE, random = Random(i.toLong()))
            val host = NwRoomHost(nwLoom(0), Pattern("game", roomKey = CODE), fakeKeyStore(0), actAs = { ActAs.Device }, admission = open)
            val hosted = CompletableDeferred<Room>()
            val hosting = backgroundScope.launch { host.start { hosted.complete(it) } }
            val joinerFactory = SeamRoomFactory(
                nwLoom(1),
                backgroundScope,
                { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
                fakeKeyStore(1),
                actAs = { ActAs.Device },
                deviceId = { "device-1" },
            )
            val joiner = joinerFactory.join(NwTag(sessionName = "game", peerKey = "dev-1", roomKey = CODE))
            val hostRoom = hosted.await()

            val admitted = joiner.roster.first { it.isNotEmpty() }
            val seated = hostRoom.roster.first { it.isNotEmpty() }
            assertAll(
                { assertEquals(1, admitted.size, "the joiner sees its host") },
                { assertEquals(1, seated.size, "the host seated the joiner") },
            )
            joiner.leave()
            hosting.cancel()
        }


    @Test
    fun `start hands a Room to onRoom and suspends until cancelled`() = runTest {
        val loom = InMemoryLoom()
        val host = NwRoomHost(loom, Pattern("test-room", roomKey = CODE), fakeKeyStore(0), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val received = CompletableDeferred<Room>()

        coroutineScope {
            val job = launch {
                host.start { room -> received.complete(room) }
            }
            val room = received.await()
            assertNotNull(room)
            assertTrue(room.selfId.value.isNotBlank(), "Room selfId must be non-blank")
            job.cancel()
        }
    }

    @Test
    fun `start a second time on the same host throws`() = runTest {
        val host = NwRoomHost(InMemoryLoom(), Pattern("dup", roomKey = CODE), fakeKeyStore(1), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

        coroutineScope {
            val firstStarted = CompletableDeferred<Unit>()
            val job = launch {
                host.start {
                    firstStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            firstStarted.await()
            yield()

            val ex = runCatchingCancellable { host.start { } }.exceptionOrNull()
            assertNotNull(ex, "second start must throw")
            assertTrue(ex is IllegalStateException, "expected IllegalStateException, got ${ex::class}")
            job.cancel()
        }
    }
}
