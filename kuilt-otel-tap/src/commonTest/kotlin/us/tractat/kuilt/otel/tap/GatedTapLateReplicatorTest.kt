@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.InternalCoroutinesApi::class)

package us.tractat.kuilt.otel.tap

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.LogRecord
import us.tractat.kuilt.otel.WarpLogRecordExporter
import us.tractat.kuilt.otel.tap.admit.LogTapJoinToken
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.store.InMemoryDurableStore
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A pull must not depend on which of the client's coroutines the scheduler starts last.
 *
 * The client starts its gate's two collectors and then its replicator's three coroutines. Each
 * sweep holds one of them back until everything else has gone quiet, which is one slow thread on
 * a real dispatcher. No load, no wall clock.
 *
 * The device comes up after the client, as in the role-inverted topology over a WebSocket: the
 * client's own first-contact frames reach a gate that has not admitted it, and are dropped there,
 * so they cannot draw the push-back that would otherwise heal a lost log.
 */
class GatedTapLateReplicatorTest {
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_700_000_000)
    }
    private val token = LogTapJoinToken.issue(Random(1), clock)
    private val config = LogTapConfig(quilterConfig = QuilterConfig(expectVirtualTime = true))

    @Test
    fun aGatedPullSeesTheLogWhicheverCoroutineStartsLast() = runTest {
        val outcomes = GATED_STARTS.associateWith {
            pullHolding(it, LogTapAdmission.Verify(token, clock, Random(7)), LogTapAdmission.Present(token.code))
        }
        assertEquals(GATED_STARTS.associateWith { LOG }, outcomes)
    }

    /** Control: the same schedules with no gate. The fabric's own inbox holds the frames. */
    @Test
    fun anOpenPullSeesTheLogWhicheverCoroutineStartsLast() = runTest {
        val outcomes = OPEN_STARTS.associateWith { pullHolding(it, LogTapAdmission.Open, LogTapAdmission.Open) }
        assertEquals(OPEN_STARTS.associateWith { LOG }, outcomes)
    }

    private suspend fun TestScope.pullHolding(start: Int, offer: LogTapAdmission, pull: LogTapAdmission): List<String?> {
        val virtual = MonotonicMillis { testScheduler.currentTime }
        val loom = InMemoryLoom()
        val pullerSeam = loom.host(Pattern("late"))
        val deviceSeam = loom.join(InMemoryTag("late"))
        val holding = HoldOneStart(StandardTestDispatcher(testScheduler), start)
        val pullerScope = CoroutineScope(backgroundScope.coroutineContext + holding)

        val client = LogTapClient(pullerSeam, pullerScope, config, pull, clock = virtual, random = Random(3))
        runCurrent()
        val host = LogTapHost(deviceSeam, exporter(), backgroundScope, config, offer, virtual, Random(2))
        runCurrent()
        assertEquals(1, holding.held, "the sweep must have held start #$start")
        holding.release()

        val pulled = try {
            client.pull().map { it.body }
        } catch (e: TimeoutCancellationException) {
            listOf("pull failed: ${e.message}")
        }
        client.close()
        host.close()
        return pulled
    }

    private suspend fun exporter() =
        WarpLogRecordExporter(replica = ReplicaId("device"), store = InMemoryDurableStore()).also { e ->
            LOG.forEachIndexed { i, body -> e.export(LogRecord(recordId = ByteString(ByteArray(8) { i.toByte() }), body = body)) }
        }

    /** Runs everything on [inner] except the [nth] task it is given, kept until [release]. */
    private class HoldOneStart(private val inner: TestDispatcher, private val nth: Int) : CoroutineDispatcher(), Delay by inner {
        private var dispatched = 0
        private var parked: Pair<CoroutineContext, Runnable>? = null
        val held: Int get() = if (parked == null) 0 else 1

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (++dispatched == nth) parked = context to block else inner.dispatch(context, block)
        }

        fun release() {
            parked?.let { (context, block) -> inner.dispatch(context, block) }
        }
    }

    private companion object {
        /** The replicator starts three coroutines; a gate starts two before them. */
        val OPEN_STARTS = 1..3
        val GATED_STARTS = 1..5
        val LOG = listOf("log 1", "log 2", "log 3")
    }
}
