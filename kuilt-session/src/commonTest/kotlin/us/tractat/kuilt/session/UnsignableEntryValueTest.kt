@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A room id or device id the key-proving exchange could never sign (#3211) is refused where the
 * caller passes it, with an `IllegalArgumentException`, at every entry point. Left to the exchange, a
 * host's unsignable room id fails every challenge as a retryable refusal its joiners can never get
 * past, and a joiner's unsignable device id fails its proof, so the join times out.
 *
 * Two values per field, one for each half of the rule the signed statements apply: an unpaired
 * surrogate, which has no UTF-8, and a string whose UTF-8 is one byte longer than a layout field
 * carries. Each refusal's message names the field, which is what shows the entry check refused it
 * rather than something further along. The control is the longest value that does fit.
 */
class UnsignableEntryValueTest {
    private fun TestScope.factory(loom: InMemoryLoom = InMemoryLoom(), store: Int = 0, deviceId: String = "device-$store") =
        SeamRoomFactory(loom, backgroundScope, { Instant.fromEpochMilliseconds(0) }, fakeKeyStore(store), actAs = { ActAs.Device }, deviceId = { deviceId })

    private suspend fun refusal(field: String, block: suspend () -> Any?) {
        val e = assertFailsWith<IllegalArgumentException> { block() }
        assertTrue(e.message.orEmpty().startsWith("$field cannot be signed"), "refused at the entry check: ${e.message}")
    }

    @Test
    fun hostRefusesAnUnsignableRoomId() = runTest {
        for (bad in UNSIGNABLE) refusal("roomId") { factory().host(Pattern("room"), roomId = RoomId(bad), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64))) }
    }

    @Test
    fun hostAdoptRefusesAnUnsignableRoomId() = runTest {
        for (bad in UNSIGNABLE) {
            refusal("roomId") { factory().adopt(FakeSeam(PeerId("h")), AdoptRole.Host(HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)), roomId = RoomId(bad))) }
        }
    }

    @Test
    fun joinRefusesAnUnsignableDeviceId() = runTest {
        for (bad in UNSIGNABLE) refusal("deviceId") { factory(deviceId = bad).join(InMemoryTag("room")) }
    }

    @Test
    fun joinerAdoptRefusesAnUnsignableDeviceId() = runTest {
        for (bad in UNSIGNABLE) {
            refusal("deviceId") { factory(deviceId = bad).adopt(FakeSeam(PeerId("j")), AdoptRole.Joiner) }
        }
    }

    @Test
    fun lobbyAwaitRoomRefusesAnUnsignableDeviceId() = runTest {
        for (bad in UNSIGNABLE) {
            val lobby = factory(deviceId = bad).electLobby(Pattern("game"), priority = 0)
            refusal("deviceId") { lobby.awaitRoom() }
            lobby.leave()
        }
    }

    /**
     * An empty id is refused at every joining entry point (#3868): a proof signs `""` exactly as it
     * signs no id, so a provider returning one would bring back the join with no device id.
     */
    @Test
    fun everyJoiningEntryPointRefusesAnEmptyDeviceId() = runTest {
        suspend fun emptyRefusal(block: suspend () -> Any?) {
            val e = assertFailsWith<IllegalArgumentException> { block() }
            assertTrue(e.message.orEmpty().startsWith("deviceId: the provider returned an empty id"), "refused for its empty id: ${e.message}")
        }
        val lobby = factory(deviceId = "").electLobby(Pattern("game"), priority = 0)
        emptyRefusal { factory(deviceId = "").join(InMemoryTag("room")) }
        emptyRefusal { factory(deviceId = "").adopt(FakeSeam(PeerId("j")), AdoptRole.Joiner) }
        emptyRefusal { lobby.awaitRoom() }
        lobby.leave()
    }

    /** The longest values that do fit are accepted: the rule refuses past the field, not at it. */
    @Test
    fun theLongestSignableValuesAreAccepted() = runTest {
        val host = factory().adopt(FakeSeam(PeerId("h")), AdoptRole.Host(HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)), roomId = RoomId(LONGEST)))
        val joiner = factory(store = 1, deviceId = LONGEST).adopt(FakeSeam(PeerId("j")), AdoptRole.Joiner)
        assertAll(
            { assertEquals(FIELD_LIMIT, LONGEST.encodeToByteArray().size, "rig: the value fills the field exactly") },
            { assertEquals(RoomId(LONGEST), host.roomId.value) },
        )
        joiner.leave()
        host.leave()
    }

    /** A host built without a room id has nothing to sign into its challenges, so it is not built. */
    @Test
    fun aHostRoomCannotBeBuiltWithoutARoomId() = runTest {
        val e = assertFailsWith<IllegalArgumentException> {
            SeamRoom(
                seam = FakeSeam(PeerId("h")),
                role = SessionRole.Host,
                scope = backgroundScope,
                clock = { Instant.fromEpochMilliseconds(0) },
                device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
                heartbeatConfig = HeartbeatConfig(),
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
            )
        }
        assertTrue(e.message.orEmpty().contains("roomId"), "refused for its missing room id: ${e.message}")
    }

    private companion object {
        /** The most bytes a layout field carries. */
        const val FIELD_LIMIT = 0xFFFF
        val LONGEST = "x".repeat(FIELD_LIMIT)
        val UNSIGNABLE = listOf("bad-\uD800-id", "x".repeat(FIELD_LIMIT + 1))
    }
}
