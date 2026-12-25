package us.tractat.kuilt.nw

import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    /**
     * Teardown while a lobby is still waiting for its first peer: the close must end that weave at once, with
     * the close's reason. Before the fix it waited out the whole weave timeout and then blamed an unreachable
     * peer, which on the JVM meant redialling a released bridge for 30 s first.
     */
    @Test
    fun closeEndsAWeaveStillWaitingForItsFirstPeer() = runTest {
        val listens = mutableListOf<String>()
        val loom = NwLoom(api = listenWatching(listens), serviceType = SERVICE_TYPE)
        val weave = async { refusalOf { loom.host(Pattern(sessionName = "host", roomKey = "secret")) } }
        testScheduler.runCurrent()
        val parkedBeforeClose = !weave.isCompleted

        val listensBeforeClose = listens.size
        loom.close()
        testScheduler.runCurrent()
        val endedByTheClose = weave.isCompleted
        val elapsed = testScheduler.currentTime
        val refusal = if (endedByTheClose) weave.await() else STILL_WAITING
        weave.cancel()

        assertAll(
            { assertEquals(1, listensBeforeClose, "the rig's weave must reach its listen") },
            { assertTrue(parkedBeforeClose, "the rig's weave must be waiting for a peer when the loom closes") },
            { assertTrue(endedByTheClose, "the close must end the waiting weave without any time passing") },
            { assertEquals(0L, elapsed, "no virtual time may pass: the weave must not run out its timeout") },
            { assertTrue(refusal.orEmpty().contains("closed"), "the weave fails with the close: $refusal") },
        )
    }

    /**
     * A close landing between [NwLoom.weave]'s entry check and its taking the session slot. The binding's own
     * availability answer is where the entry check hands off, so closing there forces the interleaving.
     */
    @Test
    fun aCloseAfterTheEntryCheckStillStartsNoSession() = runTest {
        val listens = mutableListOf<String>()
        lateinit var loom: NwLoom
        val closesDuringTheEntryCheck = object : NwApi by listenWatching(listens) {
            override fun availability(): FabricAvailability = FabricAvailability.Available.also { loom.close() }
        }
        loom = NwLoom(api = closesDuringTheEntryCheck, serviceType = SERVICE_TYPE)

        val refusal = refusalOf { loom.host(Pattern(sessionName = "host", roomKey = "secret")) }

        assertAll(
            { assertTrue(refusal.orEmpty().contains("closed"), "the weave fails with the close: $refusal") },
            { assertEquals(emptyList(), listens, "a session refused at the slot listens for nothing") },
            { assertEquals("formations=none", loom.dumpFormationState().substringAfter("serviceType=$SERVICE_TYPE ").substringBefore(" (")) },
        )
    }

    private fun listenWatching(listens: MutableList<String>): NwApi {
        val fake = FakeNwApi(FakeNwRadio(), deviceId = "d", serviceName = "s")
        return object : NwApi by fake {
            override suspend fun startListening(serviceName: String, serviceType: String) {
                listens += serviceName
                fake.startListening(serviceName, serviceType)
            }
        }
    }

    /** The weave's [IllegalStateException] message, or `null` if it returned a seam. */
    private suspend fun refusalOf(weave: suspend () -> Unit): String? =
        try {
            weave()
            null
        } catch (refused: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            refused.message.orEmpty()
        }

    private fun ownedLoom(owned: AutoCloseable): NwLoom = NwLoom(
        api = FakeNwApi(FakeNwRadio(), deviceId = "d", serviceName = "s"),
        serviceType = SERVICE_TYPE,
        selfId = PeerId("self"),
        policy = DeliveryPolicy.Reliable,
        random = Random(0),
        weaveTimeout = NwLoom.DEFAULT_WEAVE_TIMEOUT,
        wovenPathGrace = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
        weaveReturns = NwWeaveReturn.OnFirstPeer,
        maxQueuedBytes = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
        stallBound = NwLoom.DEFAULT_STALL_BOUND,
        replacementBound = NwLoom.DEFAULT_REPLACEMENT_BOUND,
        ownedBinding = owned,
    )

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        const val STILL_WAITING = "the weave is still waiting"
    }
}
