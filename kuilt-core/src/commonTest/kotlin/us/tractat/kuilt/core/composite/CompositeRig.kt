package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP

/** The two plies of a [CompositeRig]. */
internal val A = PlyId("a")
internal val B = PlyId("b")

internal val NEVER = CompletableDeferred<Unit>()

/** A payload known by its last byte. */
internal fun frame(n: Int, size: Int = 1) = ByteArray(size).also { it[size - 1] = n.toByte() }

internal fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

internal suspend fun TestScope.rig(start: List<PlyId> = listOf(A, B)): CompositeRig = CompositeRig(this, start).apply { open() }

internal class Member(val seam: Seam) {
    val id: PeerId get() = seam.selfId
    val heard = mutableListOf<Int>()

    /** Its id on ply A, when that is its only ply. */
    val transportId: PeerId get() = PeerId(id.value.removePrefix("composite-"))
}

/** One host, on plies [A] and [B] unless told otherwise. The test holds, fails or records what the host sends on each. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CompositeRig(private val test: TestScope, start: List<PlyId> = listOf(A, B)) {
    private val fabrics = listOf(A, B).associateWith { InMemoryLoom() }
    private val hosts = fabrics.mapValues { (_, loom) -> HostPly(loom, test) }
    private val dispatcher = StandardTestDispatcher(test.testScheduler)
    val plies = MutableStateFlow(start)

    /** What the host reported through `onPlyFailure`. */
    val failures = mutableListOf<PlyReconcileException>()
    lateinit var host: Seam
        private set

    fun ply(id: PlyId): HostPly = hosts.getValue(id)

    suspend fun open() {
        val desired = MutableStateFlow(plies.value.map { it to ply(it) })
        test.backgroundScope.launch { plies.collect { ids -> desired.value = ids.map { it to ply(it) } } }
        host = CompositeLoom(desired, dispatcher = dispatcher, onPlyFailure = { failures += it }).host(Pattern("host"))
        test.runCurrent()
    }

    suspend fun join(on: List<PlyId>): Member = joinUnseen(on).also {
        check(it.id in host.peers.value) { "rig: the host never saw the joiner" }
    }

    /** Joins one ply with no composite. So the ply lists it, and it never says who it is. */
    suspend fun joinWithoutAWord(on: PlyId): Seam =
        fabrics.getValue(on).join(InMemoryTag("stranger")).also { test.runCurrent() }

    suspend fun joinUnseen(on: List<PlyId>): Member {
        val seam = CompositeLoom(on.map { it to fabrics.getValue(it) }, dispatcher = dispatcher).join(InMemoryTag("join"))
        val member = Member(seam)
        test.backgroundScope.launch { seam.incoming.collect { member.heard += it.toByteArray().last().toInt() } }
        test.runCurrent()
        return member
    }
}

internal class HostPly(private val loom: InMemoryLoom, private val test: TestScope) : Loom by loom {
    var beforeSend: suspend (PeerId) -> Unit = {}
    var beforeAnnouncement: suspend () -> Unit = {}
    var inTransit: CompletableDeferred<Unit>? = null

    /** Every frame this ply took, and for whom. */
    val sent = mutableListOf<Pair<PeerId, PlyFrame>>()

    /** Whom this ply was asked to give an announcement. */
    val announced = mutableListOf<PeerId>()

    /** The data frames this ply took, by their last byte. */
    val taken: List<Int> get() = sent.mapNotNull { (_, frame) -> (frame as? PlyFrame.Data)?.payload?.last()?.toInt() }

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val seam = loom.weave(rendezvous)
        return object : Seam by seam {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                val frame = PlyFrame.decode(payload)
                if (frame is PlyFrame.Data) {
                    beforeSend(peer)
                } else {
                    announced += peer
                    beforeAnnouncement()
                }
                sent += peer to frame
                val transit = inTransit.takeIf { frame is PlyFrame.Data } ?: return seam.sendTo(peer, payload)
                test.backgroundScope.launch {
                    transit.await()
                    seam.sendTo(peer, payload)
                }
            }
        }
    }
}
