package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Whoever must not miss an event of the binding listens before anything can cause one (#2478). An event of [NwApi] is told once.
 *
 * Nothing else here would notice. On the fake radio a connection takes a dial, and a dial takes a sighting, so there is always time for a
 * listener that starts late. A real transport gives no such time. So this reads who listens, as soon as the constructor returns: a test
 * dispatcher starts nothing by itself before then, except what is started `UNDISPATCHED`.
 *
 * The canary is a coroutine with an ordinary start. If it has run, the dispatcher is eager or something let time pass, and the rest would
 * be green whatever the seam does.
 *
 * [NwApi.connectionStates] is a state, and a late listener would still see its latest value. It is asked for all the same.
 */
class NwSubscribeBeforeTriggerTest {

    private companion object {
        const val TYPE = "_kuilt._tcp"

        const val RIG_BROKEN =
            "rig broken: a DEFAULT-start coroutine ran before the assertions, so the scheduler was " +
                "pumped (or the dispatcher is eager). Every subscription assertion in this test then " +
                "passes with UNDISPATCHED deleted everywhere — it proves nothing. Remove " +
                "the pump, or restore the StandardTestDispatcher."

        fun missing(flow: String, site: String) =
            "$flow had no subscriber when $site returned — its collector is not " +
                "CoroutineStart.UNDISPATCHED, so an event emitted before the scheduler is next pumped " +
                "is silently lost on a hot, no-replay flow (#2478)"
    }

    /**
     * `NwSeam`'s `init` block subscribes every [NwApi] flow it collects synchronously, before the
     * constructor returns — so `NwLoom` cannot advertise, browse or dial into an unsubscribed seam.
     */
    @Test
    fun seamConstructionSubscribesEveryLifecycleFlowBeforeItReturns() = nwTest {
        val radio = FakeNwRadio()
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0")

        // Rig canary: DEFAULT start, so it can only have run if something pumped the scheduler.
        var pumped = false
        backgroundScope.launch { pumped = true }

        NwSeam(PeerId("peer-0"), api, backgroundScope, Random(0))

        assertAll(
            { assertFalse(pumped, RIG_BROKEN) },
            { assertTrue(api.connectionOpenedSubscriberCountForTest() >= 1, missing("connectionOpened", "NwSeam(…)")) },
            { assertTrue(api.bytesReceivedSubscriberCountForTest() >= 1, missing("bytesReceived", "NwSeam(…)")) },
            { assertTrue(api.connectionClosedSubscriberCountForTest() >= 1, missing("connectionClosed", "NwSeam(…)")) },
            { assertTrue(api.connectionStatesSubscriberCountForTest() >= 1, missing("connectionStates", "NwSeam(…)")) },
        )
    }

    /**
     * `RedialCoordinator.start()` subscribes both discovery flows before `NwLoom.weave` advertises or
     * browses — so no `endpointFound`/`endpointLost` sighting provoked by this loom's own advertise or
     * browse can be missed.
     *
     * ## Why this drives `weave` rather than the coordinator
     * `RedialCoordinator` is file-private to `NwLoom.kt`, so `weave` is the reachable construction site.
     * Starting it `UNDISPATCHED` runs the body inline on the calling thread up to `weave`'s first real
     * suspension, which is well after `redial.start()` — the seam, the coordinator, `start()`, the
     * initial `startListening` and `startBrowsing` all run inside this one uninterrupted stretch. The
     * assertions therefore observe the coordinator's subscriptions at a point where this loom has
     * *already* advertised and browsed, which is the trigger the claim names.
     *
     * A future edit that inserts a genuine dispatch into `weave` ahead of `redial.start()` reddens this
     * test. That is the intended signal, not a false red: it would move the subscription behind a
     * scheduler turn, and the advertise/browse trigger is on the other side of it.
     */
    @Test
    fun weaveSubscribesBothDiscoveryFlowsBeforeItAdvertisesOrBrowses() = nwTest {
        val radio = FakeNwRadio()
        val selfId = PeerId("peer-0")
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "svc-0", peerId = selfId.value)
        val loom = NwLoom(api, serviceType = TYPE, selfId = selfId, random = Random(0), weaveTimeout = 1.seconds)

        // Rig canary: DEFAULT start, so it can only have run if something pumped the scheduler.
        var pumped = false
        backgroundScope.launch { pumped = true }

        // Runs inline to weave's first suspension — past NwSeam(…), RedialCoordinator(…), start(),
        // startListening and startBrowsing. A lone device reaches no peer, so weave parks on its first
        // remote; backgroundScope cancels it at teardown.
        val weaving = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { loom.weave(Rendezvous.New(Pattern(sessionName = "lobby"))) }
        }

        assertAll(
            { assertFalse(pumped, RIG_BROKEN) },
            { assertTrue(api.endpointFoundSubscriberCountForTest() >= 1, missing("endpointFound", "weave")) },
            { assertTrue(api.endpointLostSubscriberCountForTest() >= 1, missing("endpointLost", "weave")) },
        )

        weaving.cancel()
    }
}
