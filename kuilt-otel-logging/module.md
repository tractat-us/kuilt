# Module kuilt-otel-logging

Capture an application's existing log output into kuilt's offline-first telemetry
buffer, through one uniform call on every platform.

An app keeps logging exactly the way it already does. `installLogCapture` wires
that output into a shared capture core that maps each log line to an OTLP-shaped
`LogRecord` and hands it to the durable buffer (`WarpLogRecordExporter` in
`kuilt-otel`). The install call, the record model, the buffer, **and the capture
edge** are identical on JVM, Android, iOS, macOS, and wasmJs: `kotlin-logging`
exposes one settable appender on every target, so a single appender hooks the
output everywhere.

## Quick start

One call turns capture on; closing the returned handle turns it off. Your log
call sites do not change.

<!-- verbatim from kuilt-otel-logging/src/commonSamples/kotlin/us/tractat/kuilt/otel/logging/Samples.kt#sampleInstallLogCapture -->
```kotlin
// The durable, offline-first buffer captured lines are written into. In
// production wire a platform WAL instead of the in-memory store.
val exporter = WarpLogRecordExporter(
    replica = ReplicaId("device-uuid-abc123"),
    store = InMemoryDurableStore(),
)

// One call, identical on JVM, Android, iOS, macOS and wasmJs. Time and
// randomness are injected — `Clock.System` and `Random.Default` in production,
// a virtual clock and a seeded RNG in a test.
val installation = installLogCapture(
    exporter = exporter,
    config = CaptureConfig(minLevel = LogLevel.INFO),
    clock = Clock.System,
    random = Random.Default,
    scope = scope,
)

// Your app keeps logging exactly the way it always has — no call-site change.
// Every line at or above INFO now also lands in the buffer.
val log = KotlinLogging.logger("com.example.Checkout")
log.info { "user checked out" }

// `close()` is how you stop capture: it restores the previous appender and
// stops buffering. Cancelling `scope` alone leaks the appender — see
// LogCaptureInstallation. Hold the handle for as long as capture should run.
return installation
```

To then pull those captured logs off the device from a test or CI process, see
the companion `kuilt-otel-tap` module.

## Following a trace

When your app runs distributed tracing, wrap the work in
`withActiveTrace(trace) { … }` and kuilt keeps and stamps the log lines that belong
to a kept trace — on an iPhone and in the browser too, not only on a server. Wire a
`CoroutineContextTraceProvider` into `installLogCapture` and the sampling gate reads
the current trace from that scope; on the JVM you can instead let the OpenTelemetry
SDK be the source (`kuilt-otel-sdk`). Both feed the same gate.

The reach of a trace differs by platform: JVM/Android propagate it across coroutine
thread hops and to child coroutines, and wasmJs is single-threaded so it always
holds within the block. On iOS/macOS the trace is reliable for a line logged
synchronously within the span (the common case); if the block suspends and resumes
on a different worker thread the trace is not carried to it — no Kotlin/Native
primitive can mirror it, and the restore is guarded so it can never corrupt another
scope's trace. `MutableTraceContextHolder` is a minimal escape hatch for code that
can't express its tracing as coroutine scopes.

## Stamping your own context onto every line

Apps usually want to know *what was going on* when a line was logged — which game
was in progress, which request was being served, which screen was open. Give
`CaptureConfig` an `attributeMapper` and it folds that context into every captured
record.

The mapper runs **at the moment the line is logged**, on the thread that logged it —
not later, when the record is written to the buffer. So a line logged during game A
is stamped with game A even if game B has already started by the time the record
lands. That matters most exactly where it is easiest to get wrong: the last few
lines of one phase and the first few of the next, which are usually the ones you
are reading the log to understand.

Two things follow. Keep the mapper cheap, because it runs on your logging path once
per captured line — though only for lines you actually keep: it is skipped for
anything that will not be recorded, whether that is a line below `minLevel`, one of
kuilt's own exporter loggers, or a line the sampling gate throws away. And it should
not throw — a mapper that throws loses that one record rather than surfacing an
error inside your `log` call.

## Keeping secrets out of the buffer

A log line can carry something that must not be kept: a join link with a key in it, or an
error that quotes the address it could not reach. Give `CaptureConfig` a `redact` function
and every captured line goes through it first. It is handed the message and each attribute
value, the exception's message included, and what it returns is what the buffer keeps:

```kotlin
CaptureConfig(redact = { text -> text.replace(linkKey, "$1***") })
```

If your function throws, the text it was given is replaced by `[redaction failed]`, so a bug
in it cannot leak the secret or break your `log` call. The logback and log4j2 add-ons apply
it too.

It covers what capture keeps, and nothing else. Your console, and the system log on Apple
devices, still show the line as you logged it.

## When your app is doing two things at once

The mapper above is installed once, for the whole app. That is the right shape for
facts that really are app-wide — the device, the build, the logger's name. It is the
wrong shape the moment your app runs **two things at the same time**.

Say a game is running against a server while a second, offline game runs over the
local mesh. The mapper has only one answer to "which game is this?", so whichever
game is *current* gets its id stamped on the other game's lines too. Later, reading
the logs, there is no way to tell them apart — and a search for the server game's id
hands back lines that never belonged to it.

So bind the id to the work instead of to the app:

```kotlin
withLogContext("session.id" to session.id) {
    runSession()
}
```

Every line logged inside that block carries `session.id`, whatever else the app is
doing alongside it. Nesting adds to the enclosing block rather than replacing it,
and the innermost wins where they set the same key. The rule is the same one all the
way up: **the narrower scope wins**, and the app-wide mapper is the widest scope
there is — so entering a session's block corrects a stale app-wide stamp rather than
losing to it. Outside any block, nothing changes.

**How far a block's context reaches depends on the platform, and on iOS, macOS and
wasm it is weaker than you might assume — worth reading before you rely on it.**

On JVM and Android it is airtight: the context follows the work across threads and
into child coroutines, so two sessions can interleave as much as they like and each
line still gets its own.

On iOS, macOS and wasm it covers a line logged **synchronously inside the block** —
the common case, and the one to design for. What it cannot do there is survive a
pause. If a session's block stops to wait for something and picks up again while a
*second* session is midway through its own block on the same thread, the first
session's next line is stamped with the **second** session's id. An iPhone app
running two sessions on the main thread is exactly that situation, so this is
ordinary rather than obscure. There is a milder version of the same thing too: a
block that starts while another is mid-flight inherits that other block's extra
keys, though its own keys still win.

So on those platforms this is a real improvement on the app-wide mapper — which is
wrong for every line of every session that isn't the current one — but it is an
improvement, not a promise. Keep a session's logging synchronous inside its block.
Closing the gap needs something Kotlin/Native does not offer yet; it is tracked in
[#2569](https://github.com/tractat-us/kuilt/issues/2569).

## When the line happened, and when we wrote it down

Your `log.info { … }` call does not write the record — it hands the line off and a
drain writes it just behind you, sometimes much later. Every captured record
therefore carries two times, and they mean different things:

- **`timestampEpochNanos`** — when the line was logged. Taken on your thread, in
  your `log` call, so it is the real event time however long the record then waits.
  This is the one to sort or print a timeline by.
- **`observedEpochNanos`** — when capture actually wrote the record down. Later, by
  however long the queue was.

The gap between them is capture latency, free of charge: if it is growing, the
export path is falling behind the app.

## Writing a capture edge

Resolve each line while the caller's context is still available, then queue the
result. `LogCapture.resolveAtEdge(NormalizedLogEvent)` returns an opaque
`ResolvedLogEvent`, or `null` for a dropped line. Both `capture` and `captureAll`
accept only resolved events; appender queues hold that type too. Resolution copies
the mapped attributes and stamps the trace and event time. A resolved trace can be
absent. The type proves resolution ran, but cannot prove it ran on the emitting thread.

This changes the public capture API. Direct callers that previously passed a
`NormalizedLogEvent` to `capture` now call `captureNow` at their log site. It
resolves before export can suspend. Custom queueing edges call `resolveAtEdge`
before enqueueing and retain `capture` or `captureAll` on the drain. The old
`activeTrace` and `resolvedAttributes` input fields are gone; a source may still
supply `emittedEpochNanos` when it already knows the event time.

## Where capture happens

One uniform appender is installed in common code on every platform. It feeds each
event into the shared core and forwards it to a per-platform passthrough so the
app's existing log output is preserved:

- **JVM / Android / wasm** — forwards to the console appender that was already
  installed.
- **iOS / macOS** — writes to the Apple unified logging system (`os_log`). The
  message is passed as the `%{public}s` *argument*, never as the format string, so
  a raw `%` in a line (e.g. `url=%20`, `100% done`) renders literally and can never
  trigger the printf-format-string crash class. The handle honours a configured
  `KotlinLoggingConfiguration.subsystem` / `.category` for filtered Console output.
  A line at `INFO` or above is stored on disk, so a sysdiagnose or a later
  `log collect` still has it. `DEBUG` and `TRACE` lines are seen only by someone
  streaming the log at the time.

## When your app logs faster than the buffer takes them

Your `log.info { … }` call does not wait for the record to be written — it hands the
line to a queue and returns, and a drain writes it just behind you. On a slow device
with a large buffer that drain can fall behind a chatty app and stay behind.

When it does fall behind it stops writing one line at a time. It takes everything
already waiting — up to `CAPTURE_BATCH_MAX` — and writes that whole run in one go,
so catching up costs far less per line than falling behind did. You get this without
asking for it, and without anything being held back to arrange it: a batch is only
ever made of lines that were *already* queued, so a lone line on a quiet app is
written just as promptly as before. One forms exactly when your app is outrunning
the drain, and never when it isn't (#2194).

The queue is bounded (`CAPTURE_QUEUE_CAPACITY`) and drops the **oldest** line when
it is full, because it lives in the host application's memory: an unbounded queue
here is unbounded heap growth in the app being observed. Suspending the caller
instead was rejected for the same reason — a slow telemetry store must never slow
down the app it is watching. Dropping the oldest matches the exporter's own
`BufferPolicy.DROP_OLDEST` below it, so both buffers on the path behave alike, and
keeps the newest lines, which are the ones a post-hoc diagnosis wants.

The loss is counted, not silent: `LogCaptureInstallation.health.value.droppedEvents`
is an exact cumulative count of lines dropped for want of queue space, and the first
drop is logged once (under a `us.tractat.kuilt.otel` logger, so the report is
excluded from capture and can never feed back into the queue it is reporting on).
Read it alongside `WarpLogRecordExporter.health`: drops climbing while the exporter
is healthy means the export path works and is simply too slow for this log volume.

## Never captures the exporter's own logs

Capture hooks the process-global logging config, so it sees every log event in the
process — including kuilt's own. The capture core drops any event from a
`us.tractat.kuilt.otel` logger before recording it. This is a safety invariant, not
a setting: the durable buffer logs when it evicts, so capturing that would feed an
eviction back into the buffer and loop.

The exclusion is deliberately **only** the exporter's own package, not kuilt's whole
namespace. A consumer that uses kuilt as its networking library depends on
`us.tractat.kuilt.session.*`, `…liveness.*`, `…raft.*`, `…nw.*` diagnostics being
captured exactly like its own application logs, so those are kept — and any code
under `us.tractat.kuilt` but outside `.otel` is captured normally. Every capture
edge inherits the rule through the one shared core.

## Stopping capture

`installLogCapture` returns a handle. Closing it (`installation.close()`) is the
way to stop capture: it restores the previously-installed appender and stops the
capturing appender from buffering any further events. Cancelling the install scope
alone is **not** sufficient — that kills the drain but leaves the appender wired
into the global config, still queueing every line into a channel nobody drains. The
queue is bounded, so that is no longer a runaway leak; it is capture doing nothing
useful while still charging your logging path for it, with `droppedEvents` climbing
by one per line once the queue fills.

## Determinism

Time and randomness are injected: the record timestamps come from a `Clock` and the
per-record id from a `Random`, both required parameters — never reached for
directly. Tests inject a virtual clock and a seeded RNG.
