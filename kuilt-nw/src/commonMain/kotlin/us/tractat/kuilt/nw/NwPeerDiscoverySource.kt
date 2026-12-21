package us.tractat.kuilt.nw

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.discovery.DiscoveryKind
import us.tractat.kuilt.core.discovery.PeerDiscoverySource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
 * collects. Build one with `appleNwDiscoverySource` on the Apple targets, or with
 * `desktopNwDiscoverySource` from `:kuilt-nw-sockets` on a desktop JVM, and fold it into a list with
 * [us.tractat.kuilt.core.discovery.discoveryRoster].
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
 * it, or the app does not declare its service type in `NSBonjourServices`, no peer is ever reported.
 * [NwApi] has no way to say that browsing failed: both flows just stay open and silent.
 *
 * **Collect only while the app is in the foreground, and start a new collection on return.** iOS can
 * end network activity while an app is suspended, and a browser that dies then may do so in silence
 * too. The list would freeze, with peers on it that have since left. A roster keeps what it has seen,
 * so build a new one as well.
 *
 * @sample us.tractat.kuilt.nw.samples.whoIsNearby
 */
public class NwPeerDiscoverySource @NwInternalApi public constructor(
    /**
     * Who comes and goes, in order. **Cold**: each collection browses on its own account, reports the peers
     * already there, and stops when the collection ends.
     */
    private val browsing: Flow<NwEndpointChange>,
) : PeerDiscoverySource {

    /** @param newApi builds the api for one collection. Never hand back a loom's: an [NwApi] holds one browser. */
    internal constructor(serviceType: String, newApi: () -> NwBrowseApi) : this(browsingWith(serviceType, newApi))

    override val kind: DiscoveryKind = NwDiscoveryKind

    /**
     * Emits an [NwPeerTag] for each peer found, and again whenever the browser reports that peer
     * anew.
     *
     * A peer can be sighted before its TXT record arrives. Its id is not known yet, so it is held back
     * until the record does. A peer that publishes no id is never listed.
     */
    override fun discoveries(): Flow<NwPeerTag> = browsing.mapNotNull { change ->
        val endpoint = change.endpoint
        if (change is NwEndpointChange.Found && endpoint.identityResolved) {
            NwPeerTag(endpoint.id, endpoint.serviceName)
        } else {
            null
        }
    }

    /**
     * Emits the [NwPeerTag.peerKey] of each peer that stops advertising. It works with no
     * [discoveries] collector, because it browses on its own account.
     *
     * **A departure is held for a two-second grace, and dropped if the peer comes back in that time.**
     * A peer that is renamed, or restarts its advertisement, is reported gone and then found again.
     * This flow and [discoveries] have a browser each, so without the wait the goodbye could reach a
     * roster after the new arrival and remove a peer that is still there.
     *
     * The wait narrows that gap and does not close it. A peer that returns *later* than the grace,
     * just as its departure is sent, can still be removed. It is listed again at its next sighting.
     *
     * Best effort: a peer that goes away without a goodbye is reported only once the OS notices.
     */
    override fun departures(): Flow<String> = channelFlow {
        val sighted = SightedPeers()
        browsing.collect { change ->
            val departure = when (change) {
                is NwEndpointChange.Found -> sighted.found(change.endpoint)
                is NwEndpointChange.Lost -> sighted.lost(change.endpoint)
            }
            // A coroutine each, so one peer's wait does not hold up another's goodbye.
            if (departure != null) launch {
                delay(DEPARTURE_GRACE)
                if (sighted.confirm(departure)) send(departure.peerKey)
            }
        }
    }
}

/**
 * One browser for each collection, on an api of its own. The collector is attached before browsing starts:
 * [NwApi]'s event flows are hot with no replay, and a peer that is already advertising can be reported from
 * inside [NwApi.startBrowsing].
 *
 * The start is inside the `try`, so a cancellation that lands during it still stops the browser.
 */
private fun browsingWith(serviceType: String, newApi: () -> NwBrowseApi): Flow<NwEndpointChange> = channelFlow {
    val api = newApi()
    launch(start = CoroutineStart.UNDISPATCHED) { api.endpointChanges.collect { send(it) } }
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

/**
 * How long [NwPeerDiscoverySource.departures] waits for a peer to come back before it reports it gone.
 * Chosen, not measured: long enough for a rename or a restarted advertisement, and short enough that a
 * name lingering on screen does not mislead anyone.
 */
internal val DEPARTURE_GRACE: Duration = 2.seconds

/**
 * Which peer id each advertised name belongs to, for one browse session, and which peers have gone but
 * may yet come back.
 *
 * The id has to be remembered, because a goodbye may name only the service and not carry the TXT
 * record the id lives in. Names are the key because one peer can hold two at once: mDNS renames a
 * colliding advertiser, and the new name can be reported before the old one goes. The peer has left
 * only when its last name has.
 *
 * Changes arrive from one collector, in order. The [lock] is for the waits, which end in coroutines of
 * their own.
 */
private class SightedPeers {
    /** One absence of one peer. Compared by identity: a peer that leaves twice has two of them. */
    class Departure(val peerKey: String)

    private val lock = reentrantLock()
    private val idByName = mutableMapOf<String, String>()
    private val pending = mutableMapOf<String, Departure>()

    /** Record a sighting. Returns the departure of the peer this name used to belong to, if any. */
    fun found(endpoint: NwEndpoint): Departure? = lock.withLock {
        if (!endpoint.identityResolved) return null
        pending.remove(endpoint.id)
        idByName.put(endpoint.serviceName, endpoint.id)?.let(::departing)
    }

    /**
     * Forget a name. Returns the departure of the peer that left with it, or `null` if the peer is
     * still up under another name or its id was never known. An id carried by the goodbye itself is
     * used when the sighting was missed, since the events are lossy.
     */
    fun lost(endpoint: NwEndpoint): Departure? = lock.withLock {
        val id = idByName.remove(endpoint.serviceName)
            ?: endpoint.id.takeIf { endpoint.identityResolved }
        id?.let(::departing)
    }

    /** Whether [departure] still stands: the peer has not been seen since, nor left again. */
    fun confirm(departure: Departure): Boolean = lock.withLock {
        val stands = pending[departure.peerKey] === departure
        if (stands) pending.remove(departure.peerKey)
        stands
    }

    /** Called under [lock]. */
    private fun departing(id: String): Departure? =
        if (id in idByName.values) null else Departure(id).also { pending[id] = it }
}
