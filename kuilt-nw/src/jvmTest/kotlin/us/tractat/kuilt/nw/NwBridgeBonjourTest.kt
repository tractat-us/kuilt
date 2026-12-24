package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Bonjour through libkuilt.dylib — mDNSResponder and Network.framework run on real threads; there is no virtual-time option here
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The public JVM [appleNwLoom] over real Bonjour on this Mac (#4189): what a desktop build does when it
 * looks for an iPhone, short of the iPhone.
 *
 * Opt-in with `-Pnw.realnet.tests=true`, like every real-network test in kuilt: Bonjour sends multicast
 * announcements on every interface. Without the flag, or off macOS, each test is recorded as skipped.
 *
 * ## One identity through the dylib (#2419)
 * A peer browsing for a desktop loom finds two things that name it: the Bonjour instance name the loom
 * advertises, and the peer id in the service's TXT record, which becomes the endpoint's id. Host election
 * picks its host by peer id, so both must be the loom's [NwLoom.selfId]. The loom advertises its id as the
 * name; since #3954 the dylib publishes that name as the TXT id. Before it, the dylib published a UUID of
 * its own, so this test was red there, which is also the proof that it reads the TXT record rather than the
 * fallback the browser uses when a record carries none (that fallback is the name, and would agree).
 *
 * What it cannot see is `identityResolved`, which the bridge's callback does not carry (#2419).
 */
@OptIn(ExperimentalUuidApi::class)
class NwBridgeBonjourTest {

    private companion object {
        /** A type no shipping app browses, so this test meets nobody else's advertisement. */
        const val SERVICE_TYPE = "_kuilt4189._tcp"
        const val ROOM_KEY = "bonjour-room-code"
        val WEAVE_TIMEOUT = 30.seconds
        val HARNESS_TIMEOUT = 90.seconds
    }

    private val observers = mutableListOf<BridgeNwApi>()

    @AfterTest
    fun tearDown() {
        // ALLOW-runCatching: non-suspend @AfterTest teardown over JNA handles — no coroutine context, and one failing close must not skip the rest.
        observers.forEach { runCatching { it.close() } }
        observers.clear()
    }

    private fun requireRealNetwork() {
        assumeTrue(
            "real Bonjour: set -Pnw.realnet.tests=true to run",
            System.getProperty("nw.realnet.tests") == "true",
        )
        assumeTrue("libkuilt.dylib is macOS-only", NwNativeLib.load() != null)
    }

    private fun freshId(role: String) = PeerId("desktop-$role-${Uuid.random().toString().take(8)}")

    @Test
    fun theAdvertisedNameAndTheTxtIdAreBothTheLoomsSelfId() = runBlocking(Dispatchers.Default) {
        requireRealNetwork()
        withTimeout(HARNESS_TIMEOUT) {
            val selfId = freshId("host")
            val loom = appleNwLoom(SERVICE_TYPE, ROOM_KEY, selfId = selfId, weaveTimeout = WEAVE_TIMEOUT)
            val observer = NwNativeLib.load()?.let { lib ->
                openBridge(lib, SERVICE_TYPE, "an observer needs no room key", NwRuntimeOpener.Bonjour)
            } ?: error("dylib vanished between the assumption and the observer")
            observers += observer

            val sighting = async(start = CoroutineStart.UNDISPATCHED) { observer.endpointFound.first { it.serviceName == selfId.value } }
            // No handler is needed (#4416): the one launch catches all but cancellation, which no handler is ever handed.
            val weaving = CoroutineScope(Dispatchers.Default + SupervisorJob())
            weaving.launch {
                runCatchingCancellable { loom.weave(Rendezvous.New(Pattern(sessionName = "quick-play", roomKey = ROOM_KEY))) }
            }
            try {
                observer.startBrowsing(SERVICE_TYPE)
                val endpoint = sighting.await()
                assertAll(
                    { assertEquals(FabricAvailability.Available, loom.availability()) },
                    { assertEquals(selfId.value, endpoint.serviceName, "the advertised name") },
                    { assertEquals(selfId.value, endpoint.id, "the TXT id the dylib published") },
                )
            } finally {
                // The weave's scope goes even if stopping the browser throws.
                try {
                    observer.stopBrowsing()
                } finally {
                    weaving.cancel()
                }
            }
        }
    }

    @Test
    fun twoDesktopLoomsWithOneRoomCodeMeetOverBonjour() = runBlocking(Dispatchers.Default) {
        requireRealNetwork()
        withTimeout(HARNESS_TIMEOUT) {
            val firstId = freshId("first")
            val secondId = freshId("second")
            val first = appleNwLoom(SERVICE_TYPE, ROOM_KEY, selfId = firstId, weaveTimeout = WEAVE_TIMEOUT)
            val second = appleNwLoom(SERVICE_TYPE, ROOM_KEY, selfId = secondId, weaveTimeout = WEAVE_TIMEOUT)
            val rendezvous = Rendezvous.New(Pattern(sessionName = "quick-play", roomKey = ROOM_KEY))

            val firstSeam = async { first.weave(rendezvous) }
            val secondSeam = second.weave(rendezvous)
            val seamOfFirst = firstSeam.await()
            try {
                assertAll(
                    { assertEquals(setOf(firstId, secondId), seamOfFirst.peers.value) },
                    { assertEquals(setOf(firstId, secondId), secondSeam.peers.value) },
                )
            } finally {
                secondSeam.close()
                seamOfFirst.close()
            }
        }
    }
}
