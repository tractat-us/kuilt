package us.tractat.kuilt.otel.sdk

import io.opentelemetry.sdk.common.CompletableResultCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The bridge from the OpenTelemetry SDK's callbacks to kuilt's `suspend` buffers, shared by
 * [KuiltLogRecordExporter], [KuiltMetricExporter] and [KuiltSpanExporter].
 *
 * [export] queues a batch and returns at once. One coroutine on the given scope hands the batches
 * to [store] in order, and completes each batch's [CompletableResultCode] with what it answered.
 *
 * **Every code completes.** An SDK caller that joins one left pending waits out its whole timeout.
 * So if the scope is cancelled, the batch being stored and every batch still queued fail, and so
 * does each later [export], [flush] and [shutdown].
 *
 * @param scope the drain coroutine's scope.
 * @param store writes one batch, and answers whether all of it is durable. An empty batch is a
 *   [flush]. It handles its own failures: a throw ends the drain, as a cancellation does.
 */
internal class ExportQueue<T>(scope: CoroutineScope, private val store: suspend (List<T>) -> Boolean) {

    private class Batch<T>(val items: List<T>, val code: CompletableResultCode)

    // A batch the drain never gets to is handed to `onUndeliveredElement` when the queue is
    // cancelled, so no code is left pending for an SDK caller that is joining it.
    private val queue = Channel<Batch<T>>(Channel.UNLIMITED, onUndeliveredElement = { it.code.fail() })

    private val drain: Job

    // Last, so the drain starts with every property above it assigned.
    init {
        drain = scope.launch { for (batch in queue) drainBatch(batch) }
        // Runs even when the scope was cancelled before the drain's first dispatch, which a
        // `finally` inside it would miss. On a normal finish the queue is already closed and empty.
        drain.invokeOnCompletion { queue.cancel() }
    }

    fun export(items: Collection<T>): CompletableResultCode {
        val code = CompletableResultCode()
        // Fails only once the queue is closed, by shutdown() or by the drain's end.
        if (queue.trySend(Batch(items.toList(), code)).isFailure) code.fail()
        return code
    }

    /** Complete once everything queued before this call has drained (FIFO marker). */
    fun flush(): CompletableResultCode = export(emptyList())

    /**
     * Stop accepting, drain what is queued, then complete. Fails if the scope was cancelled before
     * the drain finished, since batches may have been lost.
     */
    fun shutdown(): CompletableResultCode {
        val code = CompletableResultCode()
        queue.close()
        drain.invokeOnCompletion { cause -> if (cause == null) code.succeed() else code.fail() }
        return code
    }

    private suspend fun drainBatch(batch: Batch<T>) {
        var stored = false
        try {
            stored = store(batch.items)
        } finally {
            // Reached with `stored` false when the scope is cancelled mid-batch.
            if (stored) batch.code.succeed() else batch.code.fail()
        }
    }
}
