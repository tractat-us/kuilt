package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A [CompositeSeam]'s per-ply **inbound** pump must survive anything a peer can put on the wire (#1788).
 *
 * ### The hazard this pins
 * Every other pump in `attachPly` collects a *local* flow. This one collects frames a **remote peer**
 * chose, so "what if this throws" is not a question about consumer code: `PlyFrame.decode` is fed
 * peer-supplied bytes, and before #1788 a **2-byte** frame index-faulted inside `readInt` before the
 * `require` written to reject it. The throw escaped `.onEach { onPlyFrame(id, swatch) }.launchIn(plyScope)`
 * and that ply was deaf for the life of the seam — while staying `Woven`, so the composite kept
 * advertising it as a send target and nothing observable said otherwise. Any peer that can send bytes
 * could permanently deafen one ply of somebody else's composite.
 *
 * On Kotlin/Native it is worse than deafness: `plyScope`'s job is a
 * [kotlinx.coroutines.SupervisorJob], suppressing *parent* propagation is exactly what routes the throw
 * to the global handler, and with no `setUnhandledExceptionHook` installed the runtime **aborts the
 * process**. That dimension cannot be pinned from `runTest` — kotlinx-coroutines-test collects the throw
 * and reports it as a test failure, so a `runTest` body passes whether the crash is fixed or not — and is
 * pinned separately by `CompositeMalformedFrameProcessSurvivalTest` (a bare `@Test` on `macosArm64Test`),
 * which runs on a Mac only — so **these** are the tests that gate `ci-required`.
 *
 * These tests own the other half, deterministically and on every target: the frame is **dropped and
 * reported**, and the pump keeps delivering.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeInboundPumpTest {

    @Test
    fun aTwoByteFrameIsDroppedAndReportedAndThePumpKeepsDelivering() = runTest {
        val ply = FakeSeam(selfId = PeerId("ply-$PLY_NAME"), initialPeers = setOf(PeerId("ply-$PLY_NAME"), REMOTE_TRANSPORT))
        val raised = mutableListOf<PlyReconcileException>()
        val composite = CompositeLoom(
            plies = listOf(PLY to OneSeamLoom(ply) as Loom),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            onPlyFailure = { raised += it },
        ).host(Pattern("host"))
        val received = mutableListOf<Swatch>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { composite.incoming.collect { received += it } }
        runCurrent()
        ply.greet(REMOTE_TRANSPORT, REMOTE_COMPOSITE)
        runCurrent()

        // THE crash frame: a valid Data tag plus one byte, so `readInt(bytes, 1)` reaches for bytes[1..4].
        ply.deliver(REMOTE_TRANSPORT, PlyFrame.encode(PlyFrame.Data(1, byteArrayOf())).copyOf(2))
        runCurrent()
        // A good frame AFTER it. This is the assertion that matters: pre-fix the pump is already dead here
        // and this payload never arrives, no matter how long the test waits.
        ply.deliver(REMOTE_TRANSPORT, PlyFrame.encode(PlyFrame.Data(1, GOOD.encodeToByteArray())))
        runCurrent()

        assertAll(
            {
                assertEquals(
                    listOf(GOOD),
                    received.map { it.decodeToString() },
                    "the malformed frame killed this ply's inbound pump — it is deaf for the life of the seam",
                )
            },
            // Absorbed is not silent: kuilt-core is logger-free, so the drop must reach the consumer
            // carrying the ply's identity, the phase, and the decoder's own exception.
            {
                assertEquals(
                    listOf(PLY to PlyReconcileException.Phase.INBOUND),
                    raised.map { it.plyId to it.phase },
                    "a dropped frame must be reported through onPlyFailure, not swallowed",
                )
            },
            // List-shaped, not `raised.single().cause`: a `single()` on an empty list — exactly the
            // pre-fix state — makes a NoSuchElementException the failure you read first. Since #2283
            // the sibling assertions still run and ride along on it, but this names them directly.
            {
                assertEquals(
                    listOf("IllegalArgumentException"),
                    raised.map { it.cause::class.simpleName },
                    "the cause must be the decoder's rejection",
                )
            },
            // …and the ply is neither torn nor detached. Tearing would hand any peer a one-frame way to
            // remove a ply from someone else's composite.
            { assertIs<SeamState.Woven>(ply.state.value, "a malformed frame must not tear the ply's transport") },
            { assertEquals(setOf(PLY), composite.plies.value.keys, "…nor detach it from the composite") },
            { assertIs<SeamState.Woven>(composite.state.value, "…nor degrade the composite") },
        )

        composite.close(CloseReason.Normal)
    }

    @Test
    fun everyMalformedShapeAPeerCanSendIsDroppedRatherThanFatal() = runTest {
        val ply = FakeSeam(selfId = PeerId("ply-$PLY_NAME"), initialPeers = setOf(PeerId("ply-$PLY_NAME"), REMOTE_TRANSPORT))
        val raised = mutableListOf<PlyReconcileException>()
        val composite = CompositeLoom(
            plies = listOf(PLY to OneSeamLoom(ply) as Loom),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            onPlyFailure = { raised += it },
        ).host(Pattern("host"))
        val received = mutableListOf<Swatch>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { composite.incoming.collect { received += it } }
        runCurrent()
        ply.greet(REMOTE_TRANSPORT, REMOTE_COMPOSITE)
        runCurrent()

        // The empty frame, an unknown tag, a frame of protocol 20, a truncated one of each kind, numbers that no frame
        // can have, a hello that names no link, and a good frame from somebody who never said hello.
        listOf(
            byteArrayOf(),
            byteArrayOf(99),
            byteArrayOf(2, 0, 0, 0, 1, 65, 0, 0, 0, 0, 0, 0, 0, 1, 7),
            PlyFrame.encode(PlyFrame.Hello(REMOTE_COMPOSITE, 1, 1, 1)).copyOf(3),
            PlyFrame.encode(PlyFrame.Start(1, 1, 1)).copyOf(9),
            PlyFrame.encode(PlyFrame.Data(1, byteArrayOf())).copyOf(8),
            PlyFrame.encode(PlyFrame.Data(0, byteArrayOf())),
            PlyFrame.encode(PlyFrame.Start(Long.MAX_VALUE, 0, 1)),
            PlyFrame.encode(PlyFrame.Hello(REMOTE_COMPOSITE, 1, PlyFrame.NO_NAME, 1)),
        ).forEach { malformed ->
            ply.deliver(REMOTE_TRANSPORT, malformed)
            runCurrent()
        }
        ply.deliver(PeerId("stranger"), PlyFrame.encode(PlyFrame.Data(1, byteArrayOf())))
        ply.deliver(REMOTE_TRANSPORT, PlyFrame.encode(PlyFrame.Data(1, GOOD.encodeToByteArray())))
        runCurrent()

        assertAll(
            {
                assertEquals(
                    listOf(GOOD),
                    received.map { it.decodeToString() },
                    "the pump must survive every malformed shape and still deliver the frame after them",
                )
            },
            { assertEquals(MALFORMED_SHAPES, raised.size, "each dropped frame is reported exactly once") },
            {
                assertTrue(
                    raised.all { it.phase == PlyReconcileException.Phase.INBOUND && it.plyId == PLY },
                    "every report must name this ply and the inbound phase",
                )
            },
        )

        composite.close(CloseReason.Normal)
    }

    /**
     * The other half of the pump: a throw from `seam.incoming` **itself**.
     *
     * `.onEach { try { … } }.launchIn(scope)` desugars to `scope.launch { flow.onEach { … }.collect() }`,
     * so the body guard is inside the collector and sees only what `onPlyFrame` throws. An **upstream**
     * throw propagates out of `collect`, out of the `launch` body, past the `SupervisorJob` and down the
     * same abort route — so the body guard alone would leave the crash reachable through a different door.
     * `incoming` is the likeliest of a ply's five flows to take it: it is the only one that is not a
     * `StateFlow` but an arbitrary consumer-authored `Flow<Swatch>` (`MuxClientLoom` has the shape in
     * tree). An upstream throw legitimately ENDS the flow — that is what it means — so this pins that it
     * ends with a report rather than fatally.
     */
    @Test
    fun aThrowingIncomingFlowIsReportedRatherThanFatal() = runTest {
        val ply = UpstreamThrowingSeam(FakeSeam(selfId = PeerId("ply-$PLY_NAME")))
        val raised = mutableListOf<PlyReconcileException>()
        val composite = CompositeLoom(
            plies = listOf(PLY to OneSeamLoom(ply) as Loom),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            onPlyFailure = { raised += it },
        ).host(Pattern("host"))
        runCurrent()

        assertAll(
            {
                assertEquals(
                    listOf(PLY to PlyReconcileException.Phase.INBOUND),
                    raised.map { it.plyId to it.phase },
                    "a consumer flow's own throw must be reported, not escape the pump's launch",
                )
            },
            {
                assertEquals(
                    listOf(UPSTREAM_MESSAGE),
                    raised.map { it.cause.message },
                    "the cause must be the flow's own",
                )
            },
            // The ply is not torn or detached — only its inbound flow ended. Its other pumps, and the
            // composite, are untouched.
            { assertEquals(setOf(PLY), composite.plies.value.keys) },
            { assertIs<SeamState.Woven>(composite.state.value) },
        )

        composite.close(CloseReason.Normal)
    }

    /**
     * The failure hook must not be able to kill the pump it was added to make observable.
     *
     * `raisePlyFailure` used `runCatchingCancellable`, which **rethrows** every
     * `CancellationException`. A consumer observer that threw one — a logger with its own `withTimeout`,
     * say — had that throw escape the pump's own guard (the report is raised from inside it) and a
     * `CancellationException` escaping an `onEach` body **cancels that coroutine silently**: pump dead, ply
     * still `Woven`, nothing reported. #1788 item 1 verbatim, reached through the hook that exists to fix
     * it. `onPlyFailure` is non-suspending and outside any cancellation contract, so there is no
     * cancellation of ours to preserve. Only an Error escapes the observer guard.
     */
    @Test
    fun anObserverThatThrowsCancellationDoesNotKillThePump() = runTest {
        val ply = FakeSeam(selfId = PeerId("ply-$PLY_NAME"), initialPeers = setOf(PeerId("ply-$PLY_NAME"), REMOTE_TRANSPORT))
        var reports = 0
        val composite = CompositeLoom(
            plies = listOf(PLY to OneSeamLoom(ply) as Loom),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            onPlyFailure = {
                reports++
                throw CancellationException("this consumer's logger threw")
            },
        ).host(Pattern("host"))
        val received = mutableListOf<Swatch>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { composite.incoming.collect { received += it } }
        runCurrent()
        ply.greet(REMOTE_TRANSPORT, REMOTE_COMPOSITE)
        runCurrent()

        ply.deliver(REMOTE_TRANSPORT, PlyFrame.encode(PlyFrame.Data(1, byteArrayOf())).copyOf(2))
        runCurrent()
        ply.deliver(REMOTE_TRANSPORT, PlyFrame.encode(PlyFrame.Data(1, GOOD.encodeToByteArray())))
        runCurrent()

        assertAll(
            { assertEquals(1, reports, "precondition: the observer ran and threw") },
            {
                assertEquals(
                    listOf(GOOD),
                    received.map { it.decodeToString() },
                    "the observer's CancellationException escaped the guard and silently cancelled the pump",
                )
            },
        )

        composite.close(CloseReason.Normal)
    }

    /** A [Loom] weaving one given ply seam. */
    private class OneSeamLoom(private val seam: Seam) : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = seam

        override fun capability(): TransportCapability =
            TransportCapability(setOf(TransportRole.Data), FabricAvailability.Available)
    }

    /**
     * A ply [Seam] whose `incoming` throws from the flow builder itself, not from a delivered frame — the
     * upstream failure a per-frame guard is structurally blind to. Every other member delegates, so only
     * the inbound flow is pathological.
     */
    private class UpstreamThrowingSeam(delegate: FakeSeam) : Seam by delegate {
        override val incoming: Flow<Swatch> = flow { throw IllegalStateException(UPSTREAM_MESSAGE) }
    }

    private companion object {
        const val PLY_NAME = "only"
        const val GOOD = "after-the-bad-frame"
        const val UPSTREAM_MESSAGE = "this consumer's incoming flow threw"
        const val MALFORMED_SHAPES = 10
        val PLY = PlyId(PLY_NAME)
        val REMOTE_TRANSPORT = PeerId("remote-transport")
        val REMOTE_COMPOSITE = PeerId("remote-composite")
    }
}
