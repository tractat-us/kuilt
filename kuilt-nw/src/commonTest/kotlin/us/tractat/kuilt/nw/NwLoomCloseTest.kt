package us.tractat.kuilt.nw

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [NwLoom.close] ends the loom and releases what it owns, once (#4192). On the desktop JVM what it owns is
 * the bridge `appleNwLoom` opened, whose native runtime a dropped loom otherwise leaves to a `Cleaner`.
 */
class NwLoomCloseTest {

    @Test
    fun closeReleasesWhatTheLoomOwnsExactlyOnce() {
        val releases = mutableListOf<String>()
        val loom = ownedLoom(AutoCloseable { releases += "released" })

        loom.close()
        loom.close()

        assertEquals(listOf("released"), releases, "a second close must not release the binding again")
    }

    /** The shape a desktop loom takes once closed: it says why before anything listens. */
    @Test
    fun aClosedLoomRefusesToWeaveAndSaysSo() = runTest {
        val listens = mutableListOf<String>()
        val fake = FakeNwApi(FakeNwRadio(), deviceId = "d", serviceName = "s")
        val watched = object : NwApi by fake {
            override suspend fun startListening(serviceName: String, serviceType: String) {
                listens += serviceName
                fake.startListening(serviceName, serviceType)
            }
        }
        val loom = NwLoom(api = watched, serviceType = SERVICE_TYPE)
        val availableBeforeClose = loom.availability()

        loom.close()
        val failure = assertFailsWith<IllegalStateException> {
            loom.host(Pattern(sessionName = "host", roomKey = "secret"))
        }

        assertAll(
            { assertEquals(FabricAvailability.Available, availableBeforeClose, "the rig's loom must start usable") },
            { assertTrue(loom.availability() is FabricAvailability.Unavailable, "a closed loom reports Unavailable") },
            { assertTrue(failure.message.orEmpty().contains("closed"), "the refusal names the close: ${failure.message}") },
            { assertEquals(emptyList(), listens, "a closed loom listens for nothing") },
        )
    }

    private fun ownedLoom(owned: AutoCloseable): NwLoom = NwLoom(
        api = FakeNwApi(FakeNwRadio(), deviceId = "d", serviceName = "s"),
        serviceType = SERVICE_TYPE,
        selfId = PeerId("self"),
        policy = DeliveryPolicy.Reliable,
        random = Random(0),
        weaveTimeout = NwLoom.DEFAULT_WEAVE_TIMEOUT,
        wovenPathGrace = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
        ownedBinding = owned,
    )

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
    }
}
