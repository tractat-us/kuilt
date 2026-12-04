@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission

class NwRoomHostTest {

    @Test
    fun `start hands a Room to onRoom and suspends until cancelled`() = runTest {
        val loom = InMemoryLoom()
        val host = NwRoomHost(loom, Pattern("test-room"), fakeKeyStore(0), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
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
        val host = NwRoomHost(InMemoryLoom(), Pattern("dup"), fakeKeyStore(1), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))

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
