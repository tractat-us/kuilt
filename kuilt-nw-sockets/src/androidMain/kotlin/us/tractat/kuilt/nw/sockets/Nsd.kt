package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.flow.Flow

/**
 * The little of Android's `NsdManager` that finding peers takes, in plain types, because a test can neither make
 * an `NsdManager` nor stand in for one.
 *
 * Whatever is asked for here is answered later, on a thread of the system's, and may still fail long after it
 * worked. Asking may throw as well.
 */
internal interface Nsd {
    /** Publishes [advertisement] until the task it returns is stopped. */
    fun publish(advertisement: Advertisement, report: (PublishingEvent) -> Unit): NsdTask

    /** Looks for whoever advertises [serviceType] until the task it returns is stopped. */
    fun discover(serviceType: String, report: (DiscoveryEvent) -> Unit): NsdTask

    /**
     * What is known of [service] while collected: `null` once it no longer answers, and the peer again if it comes
     * back. Emits nothing before it has an answer, and may throw [NsdFailure].
     */
    fun follow(service: NsdService): Flow<FoundPeer?>
}

/** Something under way. */
internal fun interface NsdTask {
    /** Call it once. It throws an [IllegalArgumentException] if there is nothing left to stop, as `NsdManager` does. */
    fun stop()
}

internal sealed interface PublishingEvent {
    /** The network has accepted it, as [name]. Comes again if that changes. */
    data class Published(val name: String) : PublishingEvent

    /** Nothing is published any more, and there is nothing to stop. */
    data class Failed(val code: Int) : PublishingEvent

    /** Stopping it is done. */
    data object Withdrawn : PublishingEvent
}

internal sealed interface DiscoveryEvent {
    /** Comes once for each network it was heard on. */
    data class Found(val service: NsdService) : DiscoveryEvent

    /** One of its networks has lost [service]. */
    data class Lost(val service: NsdService) : DiscoveryEvent

    /** It is not looking any more, and there is nothing to stop. */
    data class Failed(val code: Int) : DiscoveryEvent
}

/**
 * Something advertised, of which nothing else is known yet.
 *
 * @property network the handle of the network it was heard on, or `null` if Android does not say. Before Android 13
 *   it never does.
 */
internal data class NsdService(val type: String, val name: String, val network: Long?)

/** `NsdManager` refused or gave up. Its codes are `NsdManager.FAILURE_…`. */
internal class NsdFailure(message: String, cause: Throwable? = null) : Exception(message, cause)
