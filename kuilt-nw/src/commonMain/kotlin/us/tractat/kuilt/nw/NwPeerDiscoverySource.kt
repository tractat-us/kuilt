package us.tractat.kuilt.nw

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.discovery.DiscoveryKind
import us.tractat.kuilt.core.discovery.PeerDiscoverySource

private val logger = KotlinLogging.logger("us.tractat.kuilt.nw.NwPeerDiscoverySource")

/** The [DiscoveryKind] of [NwPeerDiscoverySource]: peers found over the kuilt-nw fabric. */
public object NwDiscoveryKind : DiscoveryKind {
    override val id: String = "nw"
}

/**
 * A nearby peer, as [NwPeerDiscoverySource] saw it advertised.
 *
 * It carries **no room key**, so it cannot be joined with. On this fabric the room key is a bearer
 * secret that is never advertised; a joiner gets it out of band and puts it in an [NwTag].
 *
 * @property peerKey the id the peer publishes in its Bonjour TXT record, which is the
 *   [us.tractat.kuilt.core.PeerId] value a woven seam shows for it.
 * @property sessionName the peer's Bonjour instance name. A peer advertises its own id as that name,
 *   so this is normally the same string as [peerKey] and not something to show a person. After a name
 *   collision mDNS appends a suffix such as `" (2)"`, so never key on it.
 */
public data class NwPeerTag(
    override val peerKey: String,
    override val sessionName: String,
) : Tag

/**
 * Lists the peers advertising nearby on the kuilt-nw fabric, without joining anything. It is how an
 * app shows who is around before the person taps "play".
 *
 * **It only browses.** It never advertises, listens or dials, so other devices do not see this one
 * because of it. Each collection opens a browser of its own and stops it when the collection ends, so
 * starting or stopping one cannot disturb a weave on the same device. Nothing runs while nobody
 * collects. Build one with `appleNwDiscoverySource` on the Apple targets, and fold it into a list
 * with [us.tractat.kuilt.core.discovery.discoveryRoster].
 *
 * **For display only, never an election input.** Two devices browsing at the same moment can hold
 * different lists. Pick a host from [us.tractat.kuilt.core.Seam.peers] once connected; the argument is
 * in `docs/discovery-bootstrap.md`.
 *
 * **A device that advertises while it browses sees itself.** This source does not know which id is
 * yours. Drop the tag whose [NwPeerTag.peerKey] is the id your own seam presents.
 *
 * **An empty list does not mean nobody is nearby.** Browsing can raise the iOS Local Network prompt
 * the first time, so collect at a moment when that prompt makes sense to the person. If they refuse
 * it, or the app does not declare its service type in `NSBonjourServices`, no peer is ever reported,
 * and [NwApi] has no way to say that browsing failed. Both flows then stay open and silent.
 *
 * @sample us.tractat.kuilt.nw.samples.whoIsNearby
 */
public class NwPeerDiscoverySource internal constructor(
    private val serviceType: String,
    /** Builds the [NwApi] for one collection. Never hand back a loom's: an [NwApi] holds one browser. */
    private val newApi: () -> NwApi,
) : PeerDiscoverySource {

    override val kind: DiscoveryKind = NwDiscoveryKind

    /**
     * Emits an [NwPeerTag] for each peer found, and again whenever the browser reports that peer
     * anew.
     *
     * A peer can be sighted before its TXT record arrives. Its id is not known yet, so it is held back
     * until the record does. A peer that publishes no id is never listed.
     */
    override fun discoveries(): Flow<NwPeerTag> = browse { api ->
        launch(start = CoroutineStart.UNDISPATCHED) {
            api.endpointFound.collect { endpoint ->
                if (endpoint.identityResolved) send(NwPeerTag(endpoint.id, endpoint.serviceName))
            }
        }
    }

    /**
     * Emits the [NwPeerTag.peerKey] of each peer that stops advertising. It works with no
     * [discoveries] collector, because it browses on its own account.
     *
     * Best effort: a peer that goes away without a goodbye is reported only once the OS notices.
     */
    override fun departures(): Flow<String> = browse { api ->
        val sighted = SightedPeers()
        launch(start = CoroutineStart.UNDISPATCHED) {
            api.endpointFound.collect { endpoint -> sighted.found(endpoint)?.let { send(it) } }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            api.endpointLost.collect { endpoint -> sighted.lost(endpoint)?.let { send(it) } }
        }
    }

    /**
     * One browser, for one collection. [subscribe] attaches the collectors, and must do so before it
     * returns: [NwApi]'s event flows are hot with no replay, and a peer that is already advertising
     * can be reported from inside [NwApi.startBrowsing].
     *
     * The start is inside the `try`, so a cancellation that lands during it still stops the browser.
     */
    private fun <T> browse(subscribe: ProducerScope<T>.(NwApi) -> Unit): Flow<T> = channelFlow {
        val api = newApi()
        subscribe(api)
        try {
            api.startBrowsing(serviceType)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                try {
                    api.stopBrowsing()
                } catch (failure: Throwable) {
                    logger.debug(failure) { "nw.discovery.stop-failed type=$serviceType" }
                }
            }
        }
    }
}

/**
 * Which peer id each advertised name belongs to, for one browse session.
 *
 * The id has to be remembered, because a goodbye may name only the service and not carry the TXT
 * record the id lives in. Names are the key because one peer can hold two at once: mDNS renames a
 * colliding advertiser, and the new name can be reported before the old one goes. The peer has left
 * only when its last name has.
 *
 * Found and lost events are collected by two coroutines, hence the [lock].
 */
private class SightedPeers {
    private val lock = reentrantLock()
    private val idByName = mutableMapOf<String, String>()

    /** Record a sighting. Returns the id this name used to belong to, if that peer is now gone. */
    fun found(endpoint: NwEndpoint): String? = lock.withLock {
        if (!endpoint.identityResolved) return null
        idByName.put(endpoint.serviceName, endpoint.id)?.takeUnless { it in idByName.values }
    }

    /**
     * Forget a name. Returns the id of the peer that left with it, or `null` if the peer is still up
     * under another name or its id was never known. An id carried by the goodbye itself is used when
     * the sighting was missed, since [NwApi]'s events are lossy and the two collectors are unordered.
     */
    fun lost(endpoint: NwEndpoint): String? = lock.withLock {
        val id = idByName.remove(endpoint.serviceName)
            ?: endpoint.id.takeIf { endpoint.identityResolved }
        id?.takeUnless { it in idByName.values }
    }
}
