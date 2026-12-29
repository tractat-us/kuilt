package us.tractat.kuilt.conformance

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.AddedLink
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.fabric.OneSidedLink
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A [DeadLinkPair] of two [Mesh]es, over any transport.
 *
 * @param links opens a link over the transport: the end of the peer that dials, then the other's.
 * @param drainBound the meshes' own. Shorten it where time is real.
 * @param over puts the seam under test on each mesh. The default is the mesh itself.
 */
public suspend fun meshDeadLinkPair(
    favours: Favours,
    comesBack: MeshReturn,
    drainBound: Duration,
    over: suspend (Mesh) -> Seam = { it },
    links: suspend () -> Pair<Connection, Connection>,
): DeadLinkPair {
    val dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) { "no dispatcher in context" }
    return MeshPair(favours, comesBack, drainBound, over, links, dispatcher).also {
        it.start()
        it.meet()
    }
}

/** Two [Mesh]es that have no link yet, for [DeadLinkRig.strangers]. The parameters are those of [meshDeadLinkPair]. */
public suspend fun meshStrangers(
    favours: Favours,
    drainBound: Duration,
    over: suspend (Mesh) -> Seam = { it },
    links: suspend () -> Pair<Connection, Connection>,
): DeadLinkPair {
    val dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) { "no dispatcher in context" }
    return MeshPair(favours, MeshReturn.ON_THE_SAME_SEAM, drainBound, over, links, dispatcher).also { it.start() }
}

private val AWAKE = PeerId("awake")

/** [draws], and none that the other end draws too. Two links that open at one moment would otherwise tie in full, which no real draw does. */
private class OtherNonces(private val draws: Random) : Random() {
    override fun nextBits(bitCount: Int): Int = draws.nextBits(bitCount)
    override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
        draws.nextBytes(array, fromIndex, toIndex).also { for (i in fromIndex until toIndex) it[i] = (it[i] + 100).toByte() }
}

/** How many frames the winner has brought before the loser may open. An overlay's own can be among them. */
private const val WINNERS_FRAMES = 3L

/** Of real time, also where the pair's own is virtual. A mesh waits 2 s for a link that is still opening (#4875), and over a real transport they are real. */
private val MOST_HELD = 1.seconds

/** Lets the far end's `Hello` through and holds its `Open`, the second frame, until [letOpen]. So the far end has the link open first. */
private class OpensLate(private val base: Connection) : Connection by base {
    private val mayOpen = CompletableDeferred<Unit>()
    override val incoming: Flow<ByteArray> = flow {
        var frames = 0
        base.incoming.collect { frame ->
            if (++frames == 2) mayOpen.await()
            emit(frame)
        }
    }

    fun letOpen() {
        mayOpen.complete(Unit)
    }
}

private class MeshPair(
    favours: Favours,
    private val comesBack: MeshReturn,
    private val drainBound: Duration,
    private val over: suspend (Mesh) -> Seam,
    private val links: suspend () -> Pair<Connection, Connection>,
    private val dispatcher: CoroutineContext,
) : DeadLinkPair {
    private val nonces = favours.nonces()
    private val asleepNonces = OtherNonces(favours.nonces())
    private lateinit var first: OneSidedLink
    private lateinit var awakeMesh: Mesh
    private lateinit var asleepMesh: Mesh
    override lateinit var awake: Seam
        private set
    override lateinit var asleep: Seam
        private set

    suspend fun start() {
        asleepMesh = hubMesh(PeerId("asleep"), emptyList(), dispatcher, asleepNonces, limits = MeshLimits(drainBound = drainBound))
        asleep = over(asleepMesh)
        if (comesBack == MeshReturn.ON_THE_SAME_SEAM) {
            awakeMesh = hubMesh(AWAKE, emptyList(), dispatcher, nonces, limits = MeshLimits(drainBound = drainBound))
            awake = over(awakeMesh)
        }
    }

    /** Joins the two by their first link, which a test can kill. */
    suspend fun meet() {
        val (near, far) = links()
        first = OneSidedLink(near, far)
        join(first.awake, first.asleep)
    }

    override suspend fun die() = first.die()

    override suspend fun dieUnnoticed() = first.dieUnnoticed()

    override suspend fun dialAgain() {
        val (near, far) = links()
        join(near, far)
    }

    override suspend fun redialInDoubt(): Unit = coroutineScope {
        val (near, far) = links()
        launch { asleepMesh.addLink(far) }
        awakeMesh.addLink(near, redialOf = asleepMesh.selfId)
    }

    override suspend fun redialFromBothEnds(): Unit = coroutineScope {
        val (awakesNear, awakesFar) = links()
        val (asleepsNear, asleepsFar) = links()
        val lateAtAsleep = OpensLate(awakesFar)
        val lateAtAwake = OpensLate(asleepsFar)
        // Each end has opened its own link, and cannot open the other's before it is let.
        val own = listOf(
            async { awakeMesh.addLink(awakesNear, redialOf = asleepMesh.selfId) },
            async { asleepMesh.addLink(asleepsNear, redialOf = awakeMesh.selfId) },
        )
        val others = listOf(async { asleepMesh.addLink(lateAtAsleep) }, async { awakeMesh.addLink(lateAtAwake) })
        own.awaitAll()
        listOf(lateAtAsleep, lateAtAwake).forEach { it.letOpen() }
        others.awaitAll()
    }

    override suspend fun crossWithALateLoser(reader: PeerId): LateLoserSeen = coroutineScope {
        val (writes, reads) = if (reader == asleepMesh.selfId) awakeMesh to asleepMesh else asleepMesh to awakeMesh
        val (writersNear, writersFar) = links()
        val (readersNear, readersFar) = links()
        val lateAtReader = OpensLate(writersFar)
        val lateAtWriter = OpensLate(readersFar)
        val own = listOf(async { writes.addLink(writersNear) }, async { reads.addLink(readersNear) })
        val others = listOf(async { reads.addLink(lateAtReader) }, async { writes.addLink(lateAtWriter) })
        own.awaitAll()
        until { writes.links().any { it.isLive && it.framesOut > 0 } }
        val held = TimeSource.Monotonic.markNow()
        lateAtWriter.letOpen()
        val moves = others[1].await() is AddedLink.Live
        if (moves) until { reads.links().any { it.isLive && it.framesIn >= WINNERS_FRAMES } }
        lateAtReader.letOpen()
        others.awaitAll()
        when {
            !moves -> LateLoserSeen.NO
            held.elapsedNow() > MOST_HELD -> LateLoserSeen.TOO_SLOW
            else -> LateLoserSeen.YES
        }
    }

    private suspend fun until(isSo: () -> Boolean) {
        while (!isSo()) delay(1.milliseconds)
    }

    private suspend fun join(near: Connection, far: Connection): Unit = coroutineScope {
        launch { asleepMesh.addLink(far) }
        when (comesBack) {
            MeshReturn.ON_THE_SAME_SEAM -> awakeMesh.addLink(near)
            MeshReturn.ON_A_NEW_SEAM -> {
                awakeMesh = peerMesh(AWAKE, listOf(near), dispatcher, nonces, limits = MeshLimits(drainBound = drainBound))
                awake = over(awakeMesh)
            }
        }
    }

    // Each mesh owns its links, and closes them.
    override suspend fun release() {
        awake.close()
        asleep.close()
    }
}
