package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A phone that has been out of range for a while dials only every 5 s or so. Once its own path is back, it dials at once (#4572).
 * No peer answers here, so every dial after that is one that the loom owes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NwRedialWhenThePathReturnsTest {

    @Test
    fun aPathThatIsBackIsDialledAtOnce() = nwTest {
        val dials = dialsAfter(NONE to WIFI)

        assertAll(
            { assertEquals(0L, dials.first(), "at once, and not when the back-off is over: $dials") },
            { assertTrue(dials.getOrElse(1) { -1 } in 250L..320L, "and the back-off begins again: $dials") },
        )
    }

    /** With a mobile network the path is never gone. It is the Wi-Fi that leads to the others. */
    @Test
    fun aPathThatGainsAnInterfaceIsDialledAtOnce() = nwTest {
        assertEquals(0L, dialsAfter(MOBILE to MOBILE.copy(interfaces = MOBILE.interfaces + NwInterfaceType.WifiLan)).first())
    }

    /** The system reports a path again and again. Each report must not be a dial. */
    @Test
    fun aPathThatGainsNothingIsNotDialled() = nwTest {
        val dials = dialsAfter(WIFI to WIFI.copy(isExpensive = true))

        assertTrue(dials.first() > 4_900, "the back-off went on: $dials")
    }

    /** When the loom dialled, in ms since its path changed. That happens just after a dial that failed, with 5 s or more to wait for the next. */
    private suspend fun TestScope.dialsAfter(change: Pair<NwPathState, NwPathState>): List<Long> {
        val radio = FakeNwRadio()
        val base = FakeNwApi(radio, deviceId = "dev-0", serviceName = "peer-A").apply { emitPathState(change.first) }
        val api = NobodyInRange(base) { testScheduler.currentTime }
        FakeNwApi(radio, deviceId = "dev-1", serviceName = "peer-B").startListening("peer-B", TYPE)
        val loom = NwLoom(api, serviceType = TYPE, selfId = PeerId("peer-A"), random = Random(0), weaveTimeout = 100.seconds)
        val weaving = launch(start = CoroutineStart.UNDISPATCHED) { loom.join(InMemoryTag(sessionName = "lobby", peerKey = "peer-A")) }
        testScheduler.advanceTimeBy(30.seconds)
        val before = api.dials.size
        check(pumpUntil(steps = 7_000) { api.dials.size > before }) { "the loom had stopped dialling" }
        testScheduler.advanceTimeBy(10.milliseconds)

        val changed = testScheduler.currentTime
        base.emitPathState(change.second)
        testScheduler.advanceTimeBy(7.seconds)
        weaving.cancel()
        testScheduler.runCurrent()
        return api.dials.filter { it >= changed }.map { it - changed }
    }

    /** Every dial fails at once. */
    private class NobodyInRange(inner: NwApi, private val now: () -> Long) : NwApi by inner {
        val dials = mutableListOf<Long>()

        override suspend fun connect(endpoint: NwEndpoint) {
            dials += now()
        }
    }

    private companion object {
        const val TYPE = "_kuilt._tcp"
        val NONE = NwPathState(NwPathStatus.Unsatisfied, emptySet(), isExpensive = false, isConstrained = false, unsatisfiedReason = null)
        val WIFI = NONE.copy(status = NwPathStatus.Satisfied, interfaces = setOf(NwInterfaceType.WifiLan))
        val MOBILE = WIFI.copy(interfaces = setOf(NwInterfaceType.Cellular))
    }
}
