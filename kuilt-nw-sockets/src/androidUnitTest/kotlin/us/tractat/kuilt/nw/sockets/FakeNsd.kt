package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * An `NsdManager` that a test plays the system of. It holds [NsdDiscovery] to the real one's rules: two
 * advertisements never share a name, a name is held until its withdrawal is **done** and not merely asked for, and
 * stopping what is not running throws.
 */
internal class FakeNsd(private val scope: CoroutineScope) : Nsd {
    /** How long the system takes over anything it is asked. */
    var answerTime: Duration = 100.milliseconds

    /** Thrown at once by whatever is asked next, for as long as it is set. */
    var refusal: RuntimeException? = null

    /** Whether withdrawals are answered. */
    var isSilentAboutWithdrawals = false

    private val held = mutableSetOf<String>()
    val publishings = mutableListOf<Publishing>()
    val searches = mutableListOf<Search>()
    private val stories = HashMap<NsdService, MutableSharedFlow<Result<FoundPeer?>>>()

    /** Everything followed at this moment. */
    val followed = mutableListOf<NsdService>()

    override fun publish(advertisement: Advertisement, report: (PublishingEvent) -> Unit): NsdTask {
        refusal?.let { throw it }
        return Publishing(advertisement, report).also { publishings += it }
    }

    override fun discover(serviceType: String, report: (DiscoveryEvent) -> Unit): NsdTask {
        refusal?.let { throw it }
        return Search(report).also { searches += it }
    }

    override fun follow(service: NsdService): Flow<FoundPeer?> = flow {
        emitAll(story(service).onSubscription { followed += service }.onCompletion { followed -= service })
    }.let { results -> flow { results.collect { emit(it.getOrThrow()) } } }

    /** What becomes known of [service]. Heard only by whoever follows it already. */
    suspend fun tell(service: NsdService, peer: FoundPeer?): Unit = story(service).emit(Result.success(peer))

    suspend fun refuseToFollow(service: NsdService): Unit = story(service).emit(Result.failure(NsdFailure("made up")))

    private fun story(service: NsdService) = stories.getOrPut(service) { MutableSharedFlow() }

    inner class Publishing(advertisement: Advertisement, private val report: (PublishingEvent) -> Unit) : NsdTask {
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) advertisement.name else "${advertisement.name} ($it)" }.first { it !in held }
        private var isRunning = true

        init {
            held += name
            scope.launch {
                delay(answerTime)
                report(PublishingEvent.Published(name))
            }
        }

        /** The name is lost to somebody else after all. */
        fun rename(to: String) = report(PublishingEvent.Published(to))

        fun fail() {
            isRunning = false
            held -= name
            report(PublishingEvent.Failed(code = 0))
        }

        override fun stop() {
            require(isRunning) { "listener not registered" }
            isRunning = false
            scope.launch {
                delay(answerTime)
                held -= name
                if (!isSilentAboutWithdrawals) report(PublishingEvent.Withdrawn)
            }
        }
    }

    inner class Search(val report: (DiscoveryEvent) -> Unit) : NsdTask {
        var isRunning = true
            private set

        fun finds(service: NsdService) = report(DiscoveryEvent.Found(service))
        fun loses(service: NsdService) = report(DiscoveryEvent.Lost(service))

        fun fail() {
            isRunning = false
            report(DiscoveryEvent.Failed(code = 0))
        }

        override fun stop() {
            require(isRunning) { "listener not registered" }
            isRunning = false
        }
    }
}

internal fun service(name: String, network: Long? = null) = NsdService(SERVICE_TYPE, name, network)

internal fun peer(name: String, address: String = "192.168.1.30", port: Int = 7000) =
    FoundPeer(name, peerId = name, listOf(InetSocketAddress(address, port)))
