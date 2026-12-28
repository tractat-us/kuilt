@file:OptIn(ExperimentalForeignApi::class)
@file:Suppress("DEPRECATION")

package us.tractat.kuilt.mdns

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real-time mDNS flow integration test on iOS — Dispatchers.Default needed because NSNetServiceBrowser requires the main run-loop (not virtual time)
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.dataUsingEncoding
import platform.darwin.NSObject
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.RealThreadTestScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * iOS integration test for [MDNSServiceDiscoverer]'s callback→flow path.
 *
 * **Opt-in:** excluded from every test task unless `-Pmdns.multicast.tests=true` is passed. Run with:
 *
 * ```
 * ./gradlew :kuilt-mdns:iosSimulatorArm64Test -Pmdns.multicast.tests=true
 * ```
 *
 * The gating is at the **task** level (see this module's `build.gradle.kts`), so an un-run probe is
 * **absent** from the results XML. It used to be an `MDNS_MULTICAST_TESTS` env var read here with
 * `platform.posix.getenv`, with an early `return` when it was missing — and a `@Test` that returns
 * early reports **passed**, not `skipped`, so a green XML row could not distinguish "drove live
 * Bonjour end to end" from "never ran" (#2621). Nor can the clock settle it: Kotlin/Native reports
 * `time="0.0"` for runs that provably completed thousands of iterations.
 *
 * **What this covers that the fake-based tests cannot.** A `BonjourBrowser` seam now exists, so
 * `MDNSDiscoverySourceConformanceIosTest` drives the flow logic against a fake browser and
 * `BonjourServiceDetachTest` and `NetServiceBonjourBrowserTest` drive the real `ServiceDelegate` and
 * browser wiring with synthetic services. None of them hears from Bonjour: only this test runs both
 * feeds live, `NSNetServiceBrowser → delegate → callbackFlow`, so only this test shows that the
 * platform calls `didRemoveService` at all, and with the name the resolution carried.
 *
 * **Run-loop discipline:** K/N iOS tests run on the **main thread**.
 * `runBlocking` on the main thread blocks the main `CFRunLoop`, which starves
 * `NSNetServiceBrowser` (it relies on the main run-loop for Bonjour callbacks)
 * and `NSNetService` (which also registers via the run-loop). Instead, the test
 * uses [spinMainRunLoop], which pumps
 * `CFRunLoopRunInMode` in 100 ms slices and returns when a predicate is satisfied
 * or the timeout elapses. Flow collection runs on [Dispatchers.Default], which
 * does not block the main thread.
 *
 * **What this catches:** a dispatcher bug where `NSNetServiceBrowser` was being
 * set up on a background dispatcher so `scheduleInRunLoop(mainRunLoop)` never
 * registered callbacks correctly. A test collecting the flow with a real browser
 * would have timed out and failed.
 */
class MDNSServiceDiscovererIosTest {
    private val testScope = RealThreadTestScope(Dispatchers.Default)
    private var advertisedService: NSNetService? = null

    @AfterTest
    fun tearDown() {
        stopAdvertisedService()
        testScope.cancel()
    }

    /**
     * Advertises a service via [NSNetService] and asserts that
     * [MDNSServiceDiscoverer.discoveries] emits a matching [MDNSAdvertisement].
     *
     * This exercises the full callback path:
     * `NSNetServiceBrowser` delegate → `callbackFlow` → parsed [MDNSAdvertisement].
     *
     * A regression of the dispatcher bug would cause the browser to be set up on
     * a background thread, making `scheduleInRunLoop(mainRunLoop)` a no-op —
     * callbacks would never fire and this test would time out.
     */
    @Test
    fun discoverer_emits_advertisement_from_local_nsnetservice() {
        val expectedPeerId = PeerId("ios-test-peer-9820")
        advertiseService(peerId = expectedPeerId)

        var discovered: MDNSAdvertisement? = null
        testScope.launch {
            MDNSServiceDiscoverer(MDNSServiceType(SERVICE_TYPE_CANONICAL))
                .discoveries()
                .collect { ad ->
                    if (ad.serverPeerId == expectedPeerId) {
                        discovered = ad
                    }
                }
        }

        spinMainRunLoop(DISCOVERY_TIMEOUT_MS) { discovered != null }
        testScope.assertNoneEscaped()

        val ad =
            checkNotNull(discovered) {
                "MDNSServiceDiscoverer must emit an MDNSAdvertisement for the advertised service " +
                    "within ${DISCOVERY_TIMEOUT_MS}ms — callback-to-flow path may be broken " +
                    "(regression target: PR #728 dispatcher fix)"
            }
        assertTrue(
            ad.port == TEST_PORT,
            "Emitted advertisement port ${ad.port} must match advertised port $TEST_PORT",
        )
    }

    /**
     * Withdraws a live service and asserts that [MDNSServiceDiscoverer.departures], collected alone,
     * emits its peer id.
     *
     * [MDNSServiceDiscoverer.departures] emits nothing when it learns a peer, so there is no signal
     * for "now withdraw it". The service is withdrawn and re-published until a departure arrives: an
     * early withdrawal costs one round, not the verdict.
     */
    @Test
    fun a_withdrawn_service_departs_under_its_peer_id() {
        val expectedPeerId = PeerId("ios-test-peer-departing")
        var departed: String? = null
        testScope.launch {
            MDNSServiceDiscoverer(MDNSServiceType(SERVICE_TYPE_CANONICAL))
                .departures()
                .collect { if (it == expectedPeerId.value) departed = it }
        }

        repeat(DEPARTURE_ROUNDS) {
            if (departed != null) return@repeat
            advertiseService(peerId = expectedPeerId)
            spinMainRunLoop(DEPARTURE_HALF_ROUND_MS) { departed != null }
            stopAdvertisedService()
            spinMainRunLoop(DEPARTURE_HALF_ROUND_MS) { departed != null }
        }
        testScope.assertNoneEscaped()

        assertEquals(expectedPeerId.value, departed, "withdrawing the service must emit its peer id")
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Creates and publishes an [NSNetService] on [NSRunLoop.mainRunLoop] that
     * carries the minimal TXT record required by [MDNSServiceDiscoverer]:
     * `peerId` and `wsPath`.
     */
    private fun advertiseService(peerId: PeerId) {
        val ns =
            NSNetService(
                domain = "local.",
                type = MDNSServiceType(SERVICE_TYPE_CANONICAL).forNsNetServiceBrowser(),
                name = "MDNSDiscovererIosTest",
                port = TEST_PORT,
            )

        val txtDict: Map<Any?, *> =
            mapOf(
                MDNSAdvertisement.TXT_KEY_PEER_ID to peerId.value.toNSData(),
                MDNSAdvertisement.TXT_KEY_WS_PATH to MDNSAdvertisement.DEFAULT_WS_PATH.toNSData(),
            )
        ns.setTXTRecordData(NSNetService.dataFromTXTRecordDictionary(txtDict))
        ns.setDelegate(NoopNetServiceDelegate())
        ns.scheduleInRunLoop(NSRunLoop.mainRunLoop(), forMode = NSRunLoopCommonModes)
        ns.publish()
        advertisedService = ns
    }

    private fun stopAdvertisedService() {
        advertisedService?.stop()
        advertisedService?.removeFromRunLoop(NSRunLoop.mainRunLoop(), forMode = NSRunLoopCommonModes)
        advertisedService?.setDelegate(null)
        advertisedService = null
    }

    /**
     * Pumps the main `CFRunLoop` in [RUN_LOOP_SLICE_S]-second slices until
     * [predicate] returns `true` or [timeoutMs] elapses.
     *
     * This is the K/N replacement for `runBlocking { withTimeout(N) { poll } }`.
     * Blocking the main thread starves `NSNetServiceBrowser` and `NSNetService`
     * callbacks. Spinning via `CFRunLoopRunInMode` releases the run-loop between
     * slices so Bonjour can deliver its callbacks.
     */
    private fun spinMainRunLoop(
        timeoutMs: Long,
        predicate: () -> Boolean,
    ) {
        val timeout = timeoutMs.milliseconds
        val mark = TimeSource.Monotonic.markNow()
        while (!predicate() && mark.elapsedNow() < timeout) {
            CFRunLoopRunInMode(kCFRunLoopDefaultMode, RUN_LOOP_SLICE_S, true)
        }
    }

    private companion object {
        /**
         * Canonical service type (no suffix) — passed to [MDNSServiceType].
         * The platform-specific suffix (`"."`) is applied by [MDNSServiceType.forNsNetServiceBrowser].
         */
        const val SERVICE_TYPE_CANONICAL = "_kuilt-test._tcp"

        const val TEST_PORT: Int = 19500
        const val DISCOVERY_TIMEOUT_MS: Long = 15_000L
        const val RUN_LOOP_SLICE_S: Double = 0.1
        const val DEPARTURE_ROUNDS: Int = 5
        const val DEPARTURE_HALF_ROUND_MS: Long = 3_000L
    }
}

/** No-op [NSNetServiceDelegateProtocol] used by the advertising [NSNetService]. */
private class NoopNetServiceDelegate :
    NSObject(),
    NSNetServiceDelegateProtocol

/** Encodes this string as UTF-8 NSData for use in mDNS TXT record dictionaries. */
@Suppress("CAST_NEVER_SUCCEEDS")
private fun String.toNSData(): NSData =
    (this as NSString).dataUsingEncoding(NSUTF8StringEncoding)
        ?: error("UTF-8 encoding failed for: $this")
