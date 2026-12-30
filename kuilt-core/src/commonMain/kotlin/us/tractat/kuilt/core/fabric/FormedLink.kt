package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalAttested
import us.tractat.kuilt.core.keepingTime
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What one end wants of its links. The public constructor offers every feature that a link between two peers can
 * have, and turns nobody away for lacking one.
 *
 * @property offers the features it says it can do, less those its transport has by itself.
 * @property needs those it turns a peer away for lacking. Each has to be offered too, or no link could have it.
 * @property window how much it takes in on one link before the far end has to wait.
 * @property stallBound how long a far end that takes nothing is waited for, once the link is formed.
 * @property greetingBound how long the whole greeting may take, this end's own [LinkAdmission] included.
 */
public class LinkSettings internal constructor(
    internal val offers: Set<LinkFeature>,
    internal val needs: Set<LinkFeature>,
    internal val window: LinkWindow = LinkWindow.DEFAULT,
    internal val stallBound: Duration = 10.seconds,
    public val greetingBound: Duration = 10.seconds,
    internal val pathBound: Duration = DEFAULT_PATH_BOUND,
) {
    /** What the features on a link read the time from. A test under virtual time gives its own ([withTime]). */
    internal var time: TimeSource = TimeSource.Monotonic
        private set

    public constructor(greetingBound: Duration = 10.seconds) :
        this(offers = setOf(Paced), needs = emptySet(), greetingBound = greetingBound)

    init {
        require(offers.containsAll(needs)) { "a feature that is needed has to be offered: ${needs - offers}" }
        require(stallBound.isPositive() && greetingBound.isPositive() && pathBound.isPositive()) { "a limit has to be longer than nothing" }
    }

    /**
     * These settings with [feature] switched off. For a test of how an end that has it gets on with one that lacks it.
     * An app that does this gets back the fault that the feature was made for.
     */
    @CoreInternalApi
    public fun without(feature: LinkFeature): LinkSettings =
        LinkSettings(offers - feature, needs - feature, window, stallBound, greetingBound, pathBound).withTime(time)

    /** These settings with another limit on a far end that takes nothing. For a test over a real transport, which would wait out all 10 s. */
    @CoreInternalApi
    public fun withStallBound(stallBound: Duration): LinkSettings =
        LinkSettings(offers, needs, window, stallBound, greetingBound, pathBound).withTime(time)

    // No constructor parameter: that would show in the public API, as the constructor's defaults do.
    internal fun withTime(time: TimeSource): LinkSettings =
        LinkSettings(offers, needs, window, stallBound, greetingBound, pathBound).also { it.time = time }
}

/** What the two ends said about one feature that is on. */
internal class BothEnds(val mine: ByteArray, val theirs: ByteArray)

/**
 * A link that is ready for use: who is at the far end, and what the two ends agreed on.
 *
 * Only [greet] makes one, so there is one greeting for a link. [ungreeted] is the one way round it.
 *
 * @property connection the link with every agreed feature on it. It carries what the seam above sends.
 * @property agreed the features that both ends offered, with what each said.
 * @property offered the features this end offered, whether or not the far end did.
 * @property principal who the transport says is at the far end, where it says so. It is read off the raw link, so no
 *   wrapper can hide it.
 * @property lost completes when a feature finds that the link is lost. The app may have stopped reading by then, and
 *   nothing else would say so. A seam waits for [awaitLost], which hears the transport too.
 * @property streamEnded completes when the far end's stream has been read to its end, though the app may not have read
 *   what came before. Never, for an [ungreeted] link: nothing reads ahead of its app.
 * @property stallBound how long a far end, or this end's own app once the far end has left, may take nothing, and how long
 *   a link that failed a send may take to end.
 */
internal class FormedLink private constructor(
    val connection: Connection,
    val remoteId: PeerId,
    val offered: Set<LinkFeature>,
    val agreed: Map<LinkFeature, BothEnds>,
    val principal: Principal?,
    val lost: Deferred<LinkLoss>,
    private val transport: LossSignalled?,
    val streamEnded: Job,
    val stallBound: Duration,
) {
    /** How much has come from the far end ([PacedConnection.arrived]), or `null` where the link is not paced here. */
    val arrived: Long? get() = (connection as? PacedConnection)?.arrived

    /** Tell the far end that this end's app goes on, though its next frame has no room yet ([PacedConnection.appGoesOn]). A link that is not paced says nothing. */
    fun appGoesOn() {
        (connection as? PacedConnection)?.appGoesOn()
    }

    /** Whether [awaitLost] can ever return. */
    val canTellLoss: Boolean get() = agreed.isNotEmpty() || transport != null

    /** Suspends until a feature or the transport itself finds that the link is lost. */
    suspend fun awaitLost(): LinkLoss = merge(
        flow { emit(lost.await()) },
        flow { transport?.let { emit(LinkLoss.Transport(runCatchingCancellable { it.awaitLoss() }.getOrElse { failure -> failure })) } },
    ).first()

    companion object {
        /** A link with no greeting and so with no feature: for tests, and for a fabric that knows both ids already. */
        fun ungreeted(conn: Connection, remoteId: PeerId): FormedLink =
            FormedLink(conn, remoteId, emptySet(), emptyMap(), conn.attested(), CompletableDeferred(), conn as? LossSignalled, Job(), 10.seconds)

        /**
         * Open [conn] with the far end. Each end says who it is and what it offers ([Hello]), and then, if any
         * feature is on, that it has let the other in and reads the link (`Open`). It returns once both are through.
         *
         * **Every exit without a link cuts [conn]**, cancellation included, with [Connection.abort]: a far end that
         * does not read could hold up a close.
         *
         * @param selfId who this end is.
         * @param standing how this end stands with the far end, which it tells the far end if [Replaceable] is on. Asked once, as
         *   `Open` is written, and not at all for a far end that is not let in.
         * @param admission decides whether the far end is let in, before this end's `Open`. The far end waits.
         * @param expected who the far end has to be, or `null` to take whoever answers.
         * @param random draws the link's nonce.
         * @throws HelloFormatException for a far end that says no Hello, or a bad one.
         * @throws LinkNotOpenedException for a link that breaks, and for a far end that says a good Hello and then does not
         *   let this end in: it ends the link, or the limit runs out.
         * @throws HelloSelfConnectionException for a far end with this end's own id.
         * @throws HelloUnexpectedPeerException for a far end that is not [expected].
         * @throws LinkFeatureException for a far end that lacks a feature this end needs, or that offers to share one
         *   this end's transport has by itself.
         * @throws LinkRejectedException for a far end that [admission] turns away.
         * @throws LinkOpenFormatException for a bad `Open`.
         * @throws LinkGreetingException for a cancellation that is not the caller's, such as [admission]'s own time limit.
         */
        suspend fun greet(
            conn: Connection,
            selfId: PeerId,
            settings: LinkSettings,
            admission: LinkAdmission,
            dispatcher: CoroutineContext,
            random: Random = Random.Default,
            expected: PeerId? = null,
            standing: (PeerId) -> LinkStanding = { LinkStanding.NEW },
        ): FormedLink {
            // A paced link's clock keeps time (#4978), so what reads the link has to as well. Else a report could lie here unread until that clock has let
            // the far end go. On a queue of its own: a transport whose read blocks its thread, which it should not, then holds up only itself.
            @OptIn(CoreInternalApi::class)
            val single = conn.singleCollection(dispatcher.keepingTime())
            val greeting = Greeting(single, selfId, settings, conn.attested(), admission, expected) { remoteId ->
                val nonce = random.nextBytes(ReplaceableSettings.NONCE_BYTES)
                OwnEnd(settings.window, conn.traits.largestPacedFrame, ReplaceableSettings(nonce, standing(remoteId)))
            }
            try {
                val greeted = greeting.runWithin(settings.greetingBound)
                // Nothing suspends from here on, so nobody can be cancelled with the wrappers half made.
                val lost = CompletableDeferred<LinkLoss>()
                val run = LinkRun(dispatcher, settings.stallBound, settings.pathBound, settings.time) { lost.complete(it) }
                val featured = greeted.agreed.entries.fold<_, Connection>(single) { link, (feature, said) ->
                    when (feature) {
                        is OnOneLink -> feature.over(link, said.mine, said.theirs, run)
                        is AcrossLinks -> link
                    }
                }
                val offered = settings.offers - conn.traits.native
                return FormedLink(
                    featured,
                    greeted.remoteId,
                    offered,
                    greeted.agreed,
                    conn.attested(),
                    lost,
                    conn as? LossSignalled,
                    single.streamEnded,
                    settings.stallBound,
                )
            } catch (failure: Throwable) {
                greeting.cut()
                throw failure
            }
        }
    }
}

private fun Connection.attested(): Principal? = (this as? PrincipalAttested)?.principal

/** What the two ends have said, before any feature is put on the link. [agreed] is in the order of `Open`. */
private class Greeted(val remoteId: PeerId, val agreed: Map<LinkFeature, BothEnds>)

/** One end's half of one greeting. */
@OptIn(CoreInternalApi::class)
private class Greeting(
    private val link: Connection,
    private val selfId: PeerId,
    private val settings: LinkSettings,
    private val principal: Principal?,
    private val admission: LinkAdmission,
    private val expected: PeerId?,
    private val ownEnd: (remoteId: PeerId) -> OwnEnd,
) {
    private val native = link.traits.native

    /** What is waited for, for whoever reads that the time ran out. */
    private val waitingFor = atomic("the transport to take this end's Hello")

    /** Whether the far end has said a good Hello. It decides which failure the limit is. */
    private val saidHello = atomic(false)

    /**
     * [exchange], for no longer than [limit].
     *
     * In a coroutine of its own. A TCP write that waits for a peer that does not read hears no cancellation, only a
     * cut of the socket. So the link is cut first and the coroutine waited for second. What the cut makes that write
     * throw is no news, so the scope is a supervisor's.
     */
    suspend fun runWithin(limit: Duration): Greeted = supervisorScope {
        val exchange = async { exchange() }
        try {
            withTimeoutOrNull(limit) { exchange.await() }
                ?: throw ranOut(limit).also { exchange.cancel() }
        } catch (failure: Throwable) {
            cut()
            // The caller's own cancellation goes on up. One that the admission or the transport made up must not: the
            // caller is alive, and its coroutine would end without a word.
            currentCoroutineContext().ensureActive()
            if (failure !is CancellationException) throw failure
            throw LinkGreetingException("the greeting was broken off while it waited for ${waitingFor.value}", failure)
        }
    }

    private fun ranOut(limit: Duration): Exception {
        val message = "the greeting did not end within $limit: it waited for ${waitingFor.value}"
        return if (saidHello.value) LinkNotOpenedException(message) else HelloAbsentException(message)
    }

    private val isCut = atomic(false)

    /**
     * Cut the link, which will not be used. Once, however many ways out lead here. Shielded, since the reason may be a
     * cancellation. So a cancellation in here is one that the link's own abort made up, and it must not hide the reason
     * either.
     */
    suspend fun cut() {
        if (!isCut.compareAndSet(expect = false, update = true)) return
        withContext(NonCancellable) {
            try {
                link.abort()
            } catch (_: Throwable) {
                // The link is given up whether or not its transport manages to say so.
            }
        }
    }

    private suspend fun exchange(): Greeted {
        val mine = LinkHello(selfId, settings.offers - native)
        val first = onTheLink({ "the link broke before the far end said its Hello" }) {
            link.send(Hello.encode(mine))
            waitingFor.value = "the far end's Hello"
            link.incoming.firstOrNull()
        }
        val theirs = Hello.read(first ?: throw HelloAbsentException())
        saidHello.value = true
        val agreed = AgreedFeatures(mine, theirs)
        refuse(theirs, agreed)
        waitingFor.value = "this end to decide whether to let ${theirs.peerId.forLog()} in"
        if (!admission.admit(principal, theirs.peerId)) {
            throw LinkRejectedException(theirs.peerId, attested = principal != null)
        }
        return Greeted(theirs.peerId, open(theirs.peerId, agreed))
    }

    private fun refuse(theirs: LinkHello, agreed: AgreedFeatures) {
        if (theirs.peerId == selfId) throw HelloSelfConnectionException(selfId)
        if (expected != null && theirs.peerId != expected) throw HelloUnexpectedPeerException(expected, theirs.peerId)
        linkFeatures.forEach { feature ->
            if (feature in native && theirs.offers(feature)) {
                throw LinkFeatureException(feature, "${theirs.peerId.forLog()} offers to share $feature, which this end's transport says it has by itself")
            }
            if (feature in settings.needs && feature !in native && feature !in agreed.features) {
                throw LinkFeatureException(feature, "${theirs.peerId.forLog()} does not offer $feature, which this end needs")
            }
        }
    }

    /** Swap the `Open`s, if any feature is on. */
    private suspend fun open(remoteId: PeerId, agreed: AgreedFeatures): Map<LinkFeature, BothEnds> {
        val ours = agreed.open(ownEnd(remoteId)) ?: return emptyMap()
        val theirs = agreed.read(swap(ours, remoteId))
        val mine = agreed.read(ours)
        return agreed.features.associateWith { BothEnds(mine.getValue(it), theirs.getValue(it)) }
    }

    /**
     * Send [ours] and return the far end's `Open`. A far end that turns this one away ends the link. The transport tells
     * that as the end of the stream, or as a failure of the write or of the read.
     */
    private suspend fun swap(ours: ByteArray, remoteId: PeerId): ByteArray {
        val name = remoteId.forLog()
        val theirs = onTheLink({ "the link to $name broke before $name let this end in" }) {
            waitingFor.value = "the transport to take this end's Open"
            link.send(ours)
            waitingFor.value = "$name to let this end in"
            link.incoming.firstOrNull()
        }
        return theirs ?: throw LinkNotOpenedException("$name closed the link and did not let this end in")
    }

    /** What the transport throws in [use] is the link's failure, a cancellation that it made up included. */
    private suspend fun <T> onTheLink(broke: () -> String, use: suspend () -> T): T =
        try {
            use()
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            throw LinkNotOpenedException(broke(), failure)
        }
}

/** The two ends do not agree on [feature], and this end will not do without that. It costs the link. */
internal class LinkFeatureException(val feature: LinkFeature, message: String) : LinkNotOpenedException(message)

/** The greeting was broken off by a cancellation that was not its caller's, such as [LinkAdmission]'s own time limit. */
internal class LinkGreetingException(message: String, cause: Throwable) : LinkNotOpenedException(message, cause)
