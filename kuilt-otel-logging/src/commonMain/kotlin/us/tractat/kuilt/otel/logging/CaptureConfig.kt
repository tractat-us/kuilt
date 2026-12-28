@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.otel.logging

/** Attribute key under which [defaultAttributeMapper] records the logger name. */
public const val LOGGER_NAME_ATTRIBUTE: String = "logger.name"

/** Attribute key under which a capture edge may record an exception's message. */
public const val EXCEPTION_MESSAGE_ATTRIBUTE: String = "exception.message"

/**
 * What a record holds in place of any text [CaptureConfig.redact] threw on. The text itself, and the
 * exception, which may quote it, are not kept.
 */
public const val REDACTION_FAILED: String = "[redaction failed]"

/**
 * Policy for the capture core: which events to keep and how to shape their
 * attributes.
 *
 * M1 capture is **always-on**; a trace/sampling gate applies only when a `TraceContextProvider`
 * is wired into [LogCapture] (see [untracedPolicy]).
 */
public data class CaptureConfig(
    /**
     * The least severe level to capture. Events below this level are dropped
     * before any `LogRecord` is built or exported. Defaults to [LogLevel.TRACE]
     * (capture everything).
     */
    public val minLevel: LogLevel = LogLevel.TRACE,
    /**
     * What to do with a log emitted outside any active trace, when a
     * [TraceContextProvider] is configured on [LogCapture]. Ignored when no
     * provider is set (M1 always-on capture). Defaults to [UntracedPolicy.CAPTURE].
     */
    public val untracedPolicy: UntracedPolicy = UntracedPolicy.CAPTURE,
    /**
     * Maps a [NormalizedLogEvent] to the `LogRecord` attributes. Defaults to
     * [defaultAttributeMapper], which records the logger name plus the event's
     * own key/value pairs.
     *
     * **Applied at emit time, on the caller that logged** — synchronously inside the
     * `log()`/`append()` call, before the event is queued for the drain coroutine
     * (`LogCapture.resolveAtEdge`). A mapper may therefore fold *ambient* state (the
     * session or game currently in progress, a request id, the current screen) into
     * attributes and trust that a record carries the state the line was emitted
     * under, not whatever it has become by the time the record is drained (#1630).
     *
     * Two consequences:
     * - Keep it **cheap and non-blocking**. It runs on the application's logging
     *   thread, once per captured event, not once per drain batch. It is skipped for
     *   every event that produces no record (#1745): below [minLevel], one of the
     *   exporter's own loggers, or dropped by the trace/sampling gate — an unsampled
     *   trace, or an untraced event under [UntracedPolicy.DROP]. So wiring a
     *   `TraceContextProvider` with `DROP` costs a mapping only for the lines it
     *   keeps.
     * - It should not throw. A mapper that throws drops that one record; the failure
     *   is swallowed rather than propagated into the application's logging call.
     *
     * **This is a process-wide hook — for anything session-scoped, reach for
     * [withLogContext] instead.** One mapper is installed on the whole process's
     * capture edge, so it can only ever fold in whichever session/game/request is
     * *currently armed*. A process that holds two of them at once therefore stamps
     * the second one's lines with the first one's id, and nothing downstream can tell
     * (#1659). Edge resolution does not help: it fixes *when* the mapper is asked,
     * not *which* of the concurrent sessions it is able to see. Use this mapper for
     * facts that really are process-wide (the device id, the build, the logger name)
     * and [withLogContext] for anything bound to a unit of work. Where both set a
     * key, the scope wins.
     */
    public val attributeMapper: (NormalizedLogEvent) -> Map<String, String> = ::defaultAttributeMapper,
    /**
     * Scrubs secrets out of a line before it is kept. It is given each piece of text the record would
     * hold, one at a time, and what it returns is held instead: the message, and every attribute value,
     * which includes the exception's message ([EXCEPTION_MESSAGE_ATTRIBUTE]), what [attributeMapper]
     * added and what [withLogContext] added. Defaults to keeping the text as it was logged.
     *
     * Every capture edge applies it: `kotlin-logging`, logback and log4j2. It runs after
     * [attributeMapper], on the caller that logged and before the event is queued, so nothing
     * downstream, the durable buffer and the tap included, sees the original. Like the mapper it runs
     * only for lines that are kept, and it must be cheap.
     *
     * **If it throws, the text it threw on is replaced by [REDACTION_FAILED]**, whatever it threw. The
     * rest of the line is kept, and nothing reaches the application's logging call.
     *
     * **What it does not cover:**
     * - The platform's own log output. Capture passes each line on to the console, or to Apple's unified
     *   log, as it was logged.
     * - Attribute keys. Don't put a secret in one.
     * - Records that reach the exporter without a capture edge, such as those from an OpenTelemetry SDK
     *   bridge. Scrub those where they are made.
     *
     * @sample us.tractat.kuilt.otel.logging.sampleRedact
     */
    @IntroducedAt("0.7.10") public val redact: (String) -> String = ::unredacted,
)

/** The default [CaptureConfig.redact]: keeps every line as it was logged. */
private fun unredacted(text: String): String = text

/**
 * The default [CaptureConfig.attributeMapper]: records the logger name under
 * [LOGGER_NAME_ATTRIBUTE], then the event's own attributes (which therefore win
 * on key collision).
 */
public fun defaultAttributeMapper(event: NormalizedLogEvent): Map<String, String> =
    buildMap {
        put(LOGGER_NAME_ATTRIBUTE, event.loggerName)
        putAll(event.attributes)
    }
