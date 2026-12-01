package us.tractat.kuilt.test

import kotlin.coroutines.cancellation.CancellationException

/**
 * Asserts [build] throws the real-time check of [entryPoint] itself, the throw a type or function
 * makes when it is built under a `TestDispatcher` while still reading a real clock or an unseeded
 * random (`checkNoRealTimeUnderTestDispatcher` in `:kuilt-core`).
 *
 * The message must open with [entryPoint], spelled as the consumer called it, and tell the caller
 * to pass each of [parameters] (the "as `name`." each source's sentence ends with). It must not
 * contain any of [neverMentions]: an entry point that seeds its own random passes `"Random"` here,
 * so the message never asks for a random the caller has no way to give.
 *
 * Every entry point that builds a `Quilter` runs this check before the Quilter's own, so a renamed
 * parameter, or an entry point that forwards to another and lets that one's name through, reds
 * here rather than sending a consumer to a name it has never seen.
 *
 * ```kotlin
 * assertRealTimeCheckNames("overlayServer", "replicationClock", "replicationRandom") {
 *     overlayServer(self, coreSeam, directorySeam, backgroundScope, clock = { 0L })
 * }
 * ```
 *
 * @throws AssertionError when [build] returns normally, or when the message misses any of the
 *   above. Any throwable [build] raises other than an [IllegalStateException] propagates as itself.
 */
public inline fun assertRealTimeCheckNames(
    entryPoint: String,
    vararg parameters: String,
    neverMentions: List<String> = emptyList(),
    build: () -> Unit,
) {
    val thrown = try {
        build()
        null
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (check: IllegalStateException) {
        check
    }
    assertRealTimeCheckMessage(thrown, entryPoint, parameters.asList(), neverMentions)
}

/** The assertions of [assertRealTimeCheckNames], out of line so the inlined body stays small. */
@PublishedApi
internal fun assertRealTimeCheckMessage(
    thrown: IllegalStateException?,
    entryPoint: String,
    parameters: List<String>,
    neverMentions: List<String>,
) {
    if (thrown == null) throw AssertionError("expected $entryPoint to throw its real-time check, but it returned")
    val message = thrown.message.orEmpty()
    val checks = buildList<() -> Unit> {
        add {
            if (!message.startsWith("$entryPoint constructed under a TestDispatcher")) {
                throw AssertionError("names $entryPoint, the entry point the caller called: $message")
            }
        }
        parameters.forEach { parameter ->
            add {
                if ("as `$parameter`." !in message) {
                    throw AssertionError("tells the caller to pass `$parameter`: $message")
                }
            }
        }
        neverMentions.forEach { word ->
            add {
                if (word in message) throw AssertionError("never mentions $word: $message")
            }
        }
    }
    assertAll(*checks.toTypedArray())
}
