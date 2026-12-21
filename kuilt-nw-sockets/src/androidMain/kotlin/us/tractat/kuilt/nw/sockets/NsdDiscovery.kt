package us.tractat.kuilt.nw.sockets

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.FabricAvailability
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.sockets.NsdDiscovery")

/** How long Android has to say that a name is withdrawn. It is only asked to, and normally answers at once. */
internal val WITHDRAWAL_LIMIT = 10.seconds

private val FIRST_RETRY = 1.seconds
private val SLOWEST_RETRY = 30.seconds

/** How many services are followed at a time. Each is work for the system, and strangers can make up any number. */
internal const val FOLLOWED_AT_ONCE = 64

/** How long a service that says nothing keeps its place while others wait for one. */
internal val TURN = 5.seconds

/**
 * [PeerDiscovery] over Android's own Bonjour. It looks on every network the phone is on, and follows it to
 * another: the system does that, and reports a peer once for each network it is heard on. Those are taken for one.
 */
internal class NsdDiscovery(private val nsd: Nsd) : PeerDiscovery {

    /** `NsdManager` starts quite happily with no Wi-Fi, and on a network that drops multicast. */
    override val availability: FabricAvailability = FabricAvailability.Unknown(
        "peers are found by multicast, and a guest network or a refused permission can block that without saying so",
    )

    override fun advertise(advertisement: Advertisement): Flow<String> = flow {
        val events = Channel<PublishingEvent>(Channel.UNLIMITED)
        val publishing = asking("publish") { nsd.publish(advertisement) { events.trySend(it) } }
        var isOver = false
        try {
            for (event in events) {
                if (event is PublishingEvent.Published) {
                    emit(event.name)
                } else {
                    isOver = true
                    throw NsdFailure("the advertisement ended: $event")
                }
            }
        } finally {
            if (!isOver) withContext(NonCancellable) { withdraw(publishing, events) }
        }
    }.distinctUntilChanged()

    /** Returns once Android has said that nothing is published any more. */
    private suspend fun withdraw(publishing: NsdTask, events: Channel<PublishingEvent>) {
        publishing.stopIfRunning()
        withTimeoutOrNull(WITHDRAWAL_LIMIT) {
            while (events.receive() is PublishingEvent.Published) Unit // it was still on its way
        } ?: log.warn { "nw.nsd.withdraw-unanswered waited=$WITHDRAWAL_LIMIT" }
    }

    /** Never ends or fails by itself. If Android stops looking, everybody is lost and it is asked again. */
    override fun browse(serviceType: String): Flow<PeerSighting> = flow {
        var pause = FIRST_RETRY
        var known = emptyMap<String, FoundPeer>()
        peersNearby(serviceType)
            .onEach { if (it.isNotEmpty()) pause = FIRST_RETRY }
            .retryWhen { failure, _ ->
                if (failure !is NsdFailure) return@retryWhen false
                log.warn(failure) { "nw.nsd.browse-failed type=$serviceType retryIn=$pause" }
                emit(emptyMap())
                delay(pause)
                pause = pause.doubled()
                true
            }
            .collect { now ->
                changes(known, now).forEach { emit(it) }
                known = now
            }
    }

    /** Everybody nearby, by name, each time that changes. */
    private fun peersNearby(serviceType: String): Flow<Map<String, FoundPeer>> = channelFlow {
        val heard = MutableStateFlow(emptyMap<NsdService, FoundPeer>())
        launch { heard.collect { send(merged(it.values)) } }
        val places = Semaphore(FOLLOWED_AT_ONCE)
        val followed = HashMap<NsdService, Followed>()
        val events = Channel<DiscoveryEvent>(Channel.UNLIMITED)
        val looking = asking("discover") { nsd.discover(serviceType) { events.trySend(it) } }
        var isOver = false
        try {
            for (event in events) when (event) {
                is DiscoveryEvent.Found ->
                    followed.getOrPut(event.service) { Followed(launch { follow(event.service, places, heard) }) }.times++
                is DiscoveryEvent.Lost -> {
                    // Before Android 13 a service heard on two networks is found twice with nothing to tell them apart.
                    val lost = followed[event.service] ?: continue
                    if (--lost.times > 0) continue
                    followed -= event.service
                    lost.following.cancelAndJoin() // or it could still report what it had just heard
                    heard.update { it - event.service }
                }
                is DiscoveryEvent.Failed -> {
                    isOver = true
                    throw NsdFailure("discovery ended: $event")
                }
            }
        } finally {
            if (!isOver) looking.stopIfRunning()
        }
    }

    private class Followed(val following: Job) {
        var times = 0
    }

    /** Keeps [heard] up to date about [service] until cancelled. */
    private suspend fun follow(service: NsdService, places: Semaphore, heard: MutableStateFlow<Map<NsdService, FoundPeer>>) {
        var pause = FIRST_RETRY
        while (true) {
            places.withPermit {
                coroutineScope {
                    val following = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            nsd.follow(service).collect { peer ->
                                if (peer != null) pause = FIRST_RETRY // what failed before has passed
                                heard.update { if (peer == null) it - service else it + (service to peer) }
                            }
                        } catch (failure: NsdFailure) {
                            log.debug(failure) { "nw.nsd.follow-failed name=${service.name}" }
                        }
                    }
                    // Whoever makes up names could otherwise hold every place, and nobody else would be found.
                    do delay(TURN) while (following.isActive && (service in heard.value || places.availablePermits > 0))
                    following.cancel()
                }
            }
            heard.update { it - service }
            delay(pause)
            pause = pause.doubled()
        }
    }
}

private fun Duration.doubled(): Duration = (this * 2).coerceAtMost(SLOWEST_RETRY)

/** Runs [ask], which is a call into the system and may throw anything unchecked. */
internal inline fun <T> asking(what: String, ask: () -> T): T = try {
    ask()
} catch (failure: RuntimeException) {
    throw NsdFailure("could not $what", failure)
}

/** It may have ended by itself just now, and then there is nothing to stop. */
internal fun NsdTask.stopIfRunning() {
    try {
        stop()
    } catch (_: IllegalArgumentException) {
        // What it says when it had ended.
    }
}
