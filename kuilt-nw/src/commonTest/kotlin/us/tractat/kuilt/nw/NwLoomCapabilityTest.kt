package us.tractat.kuilt.nw

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [NwLoom] self-reports the Network.framework fabric's roles: it both discovers
 * peers (mDNS/Bonjour) and carries data.
 */
class NwLoomCapabilityTest {
    @Test
    fun declaresDiscoveryAndDataRoles() {
        val loom = NwLoom(
            api = FakeNwApi(FakeNwRadio(), deviceId = "d", serviceName = "s"),
            serviceType = "_kuilt._udp",
        )
        val capability = loom.capability()
        assertEquals(setOf(TransportRole.Discovery, TransportRole.Data), capability.roles)
        assertEquals(FabricAvailability.Available, capability.availability)
    }

    /**
     * A loom whose binding answers [FabricAvailability.Unavailable] refuses a weave at once, with the
     * binding's reason, and starts no listener (#4189). This is the shape `appleNwLoom` takes on a JVM off
     * macOS: the loom exists so [NwLoom.availability] can say why, and a weave on it fails the way
     * `nwHost`/`nwJoin` always have, rather than listening for [NwLoom.DEFAULT_WEAVE_TIMEOUT] and then
     * reporting an unreachable peer it never looked for.
     */
    @Test
    fun weaveOnAnUnavailableBindingThrowsItsReasonWithoutListening() = runTest {
        val listens = mutableListOf<String>()
        val fake = FakeNwApi(FakeNwRadio(), deviceId = "d", serviceName = "s")
        val unavailable = object : NwApi by fake {
            override fun availability(): FabricAvailability = FabricAvailability.Unavailable("no radio here")

            override suspend fun startListening(serviceName: String, serviceType: String) {
                listens += serviceName
                fake.startListening(serviceName, serviceType)
            }
        }
        val loom = NwLoom(api = unavailable, serviceType = "_kuilt._tcp")

        val failure = assertFailsWith<IllegalStateException> {
            loom.host(Pattern(sessionName = "host", roomKey = "secret"))
        }
        assertAll(
            { assertEquals(FabricAvailability.Unavailable("no radio here"), loom.availability()) },
            { assertTrue(failure.message.orEmpty().contains("no radio here"), "reason carried: ${failure.message}") },
            { assertEquals(emptyList(), listens, "a refused weave listens for nothing") },
        )
    }
}
