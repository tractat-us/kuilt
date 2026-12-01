@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Under a `TestDispatcher`, a [RoomReplicator] left on its real-time defaults throws naming
 * `RoomReplicator` and its parameters rather than the `Quilter` it returns (#3890). Its
 * parameters share the Quilter's names, so this pins the entry point, not the words.
 */
class RoomReplicatorRealTimeEntryPointTest {

    @Test
    fun roomReplicatorNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val room = SeamRoomFactory(
                InMemoryLoom(),
                backgroundScope,
                { Instant.fromEpochMilliseconds(0L) },
                fakeKeyStore(0),
                deviceId = { "device-0" },
            ).host(Pattern("Alice"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory()))
            val message = assertFailsWith<IllegalStateException> {
                RoomReplicator(
                    room = room,
                    id = "real-time",
                    initial = GCounter.ZERO,
                    stateSerializer = GCounter.serializer(),
                    scope = backgroundScope,
                )
            }.message.orEmpty()
            assertAll(
                {
                    assertTrue(
                        message.startsWith("RoomReplicator constructed under a TestDispatcher"),
                        "names RoomReplicator, the entry point the caller called: $message",
                    )
                },
                { assertTrue("as `clock`." in message, "tells the caller to pass `clock`: $message") },
                { assertTrue("as `random`." in message, "tells the caller to pass `random`: $message") },
            )
        }
}
