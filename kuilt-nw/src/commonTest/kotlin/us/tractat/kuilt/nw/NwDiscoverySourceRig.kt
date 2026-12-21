package us.tractat.kuilt.nw

import kotlinx.coroutines.delay
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

internal const val DISCOVERY_TYPE = "_kuilt._tcp"

/**
 * An [NwPeerDiscoverySource] over a [FakeNwRadio], keeping every [FakeNwApi] the source built so a
 * test can see what it did with them (#4355).
 */
internal class NwDiscoverySourceRig(
    val radio: FakeNwRadio = FakeNwRadio(),
    private val decorate: (FakeNwApi) -> NwBrowseApi = { it },
) {
    /** One api per collection, in the order the collections began. */
    val sessions = mutableListOf<FakeNwApi>()

    val source = NwPeerDiscoverySource(DISCOVERY_TYPE) {
        val id = "browser-${sessions.size}"
        decorate(FakeNwApi(radio, deviceId = id, serviceName = id).also { sessions += it })
    }

    fun browsing(): List<FakeNwApi> = sessions.filter { radio.isBrowsing(it.deviceId) }

    /**
     * Let every collection already begun reach a live browser, and check at least one did. The source
     * opens its browser in a coroutine of its own, which a collector's `onStart` says nothing about.
     * Virtual time does not move until everything due now has run, so one tick is enough.
     */
    suspend fun awaitBrowsing() {
        delay(1.milliseconds)
        assertTrue(browsing().isNotEmpty(), "rig: no collection opened a browser (${sessions.size} built)")
    }
}
