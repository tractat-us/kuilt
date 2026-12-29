# Capturing

Your app is misbehaving on a phone that isn't on your desk — a tester's device, or
an iOS simulator on a CI machine. The lines that would tell you *why* are scrolling
past inside the running app, and you can't get to them: there's no file to open and
no cable long enough.

kuilt closes that gap with two small calls. One **captures** the logs your app
already writes into a safe on-device buffer. The other lets a test or CI job
**reach in and pull them out** — every line, in order, exactly as the app wrote
them. Your logging code does not change at all.

```kotlin
// On the device — the app logs the way it always has:
val log = KotlinLogging.logger("com.example.Checkout")
log.info { "user checked out" }

// In a test or CI job — reach in and take the logs:
val logs = client.pull()        // every line the device buffered, in order, no repeats
```

This page is the practical how-to. For the story of *why* it works — and why it's
two calls and not a project — read
[Reaching into a device for its logs](https://github.com/tractat-us/kuilt/blob/main/docs/log-capture-and-extraction.md).

## Capture: record your existing logs

Call `installLogCapture` once at startup. From then on, every line your app logs
through `kotlin-logging` is also written into a durable, offline-first buffer (a
`WarpLogRecordExporter`). You change nothing at your call sites — `log.info { … }`
stays `log.info { … }`.

<!-- verbatim from kuilt-otel-logging/src/commonSamples/kotlin/us/tractat/kuilt/otel/logging/Samples.kt#sampleInstallLogCapture -->
```kotlin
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
```

Give each device a name of its own as its `ReplicaId`. The buffer writes under that name plus the
time it began and a random end, and makes a new one whenever it starts without its earlier log. So
an app that keeps its buffer in memory, as here, can restart without its new lines being taken for
its old ones. A server that collects its logs keeps both, up to the server's own `maxRecords`. Past
that, the lines from the device's earlier run go first.

The same call is used on every platform — JVM, Android, iOS, macOS and the
browser. `CaptureConfig(minLevel = …)` is the only filter in this first
milestone: capture keeps **everything** at or above that level, so the one line
you needed is never thrown away by a sampler.

### Keeping secrets out of it

If a line could hold a key, a token or a password, pass a `redact` function in
`CaptureConfig`. It is given the message and every attribute value of each line, and
the buffer keeps what it returns. If it throws, that text is dropped rather than kept.
Your console and the Apple system log still show the line as you logged it.

<!-- verbatim from kuilt-otel-logging/src/commonSamples/kotlin/us/tractat/kuilt/otel/logging/Samples.kt#sampleRedact -->
```kotlin
val exporter = WarpLogRecordExporter(ReplicaId("device"), InMemoryDurableStore())
// Built once, not per line: the hook runs on your logging path.
val linkKey = Regex("([?&]k=)[^&\\s]+")
val config = CaptureConfig(redact = { text -> text.replace(linkKey, "$1***") })
val capture = LogCapture(exporter, config, Clock.System, Random.Default)

capture.captureNow(NormalizedLogEvent(LogLevel.INFO, "com.example.Host", "join at http://10.0.0.2/?k=s3cret"))

val kept = exporter.snapshot().toList().single()
check(kept.body == "join at http://10.0.0.2/?k=***")
```

### Stopping capture

`installLogCapture` returns a handle. Closing it is the way to stop capture — it
restores the appender that was there before and stops buffering further lines.

<!-- verbatim from kuilt-otel-logging/src/commonTest/kotlin/us/tractat/kuilt/otel/logging/CaptureEdgeTest.kt#closeRestoresPreviousAppenderAndStopsCapture -->
```kotlin
installation.close()
```

Cancelling the scope alone is **not** enough: that stops the drain but leaves the
capturing appender wired into the global logging config, still putting every line
into a queue nothing is reading. The queue is capped (below), so this won't eat your
app's memory — but capture is doing no useful work while still costing you something
on every log call. Hold the handle for as long as capture should run, then close it.

### When your app logs faster than the buffer can take them

Writing a line to the on-device buffer takes a moment, and your app's `log.info { … }`
call doesn't wait for it — the line is handed to a queue and written just behind you.
Usually that queue is empty. But on a slow device with a large buffer, writing can
fall behind a chatty app and stay behind, and then the queue only grows.

kuilt does not let it grow forever, because that queue lives in *your app's* memory:
it holds a bounded number of lines (`CAPTURE_QUEUE_CAPACITY`) and, once full, drops
the oldest to make room for the newest. Your logging call is never slowed down and
never fails — a telemetry buffer must not slow down the app it is watching.

Dropping is honest rather than silent. Every dropped line is counted on
`installation.health.value.droppedEvents`, and the first drop is logged once. So if you
ever wonder whether you are seeing everything, read that number: zero means nothing
was lost. If it is climbing, the fix is a cheaper buffer or a quieter log level —
a bigger queue would only postpone the same loss while holding more of your memory.

### Two platform notes

- **iOS / macOS.** Capture still forwards each line to the Apple system log
  (`os_log`), so filtering in Console.app by your app's subsystem and category
  keeps working. kuilt writes the message as an *argument*, never as the format
  string, so a stray `%` in a line (a URL with `%20`, "100% done") renders
  literally and can never trigger the printf-format-string crash. Lines at `INFO`
  and above are stored on disk, so a sysdiagnose taken later still has them;
  `DEBUG` and `TRACE` reach only someone streaming the log at the time.
- **JVM.** Installing capture routes your `kotlin-logging` output through kuilt's
  appender, so while capture is on it no longer flows through SLF4J — your
  logback/log4j formatting and other libraries' raw SLF4J output aren't captured.
  The scope is *your app's own `kotlin-logging`*, identically on every platform. A
  `:kuilt-otel-logback` add-on that captures every SLF4J logger on the JVM is a
  planned, additive option.

## Pull or tail: take the logs off the device

Capture fills the buffer; the **tap** moves it to another machine. Turn it on with
`installLogTap` on the device, then join from a test or harness with a
`LogTapClient` and either `pull()` the backlog once or `tail()` it live.

<!-- verbatim from kuilt-otel-tap/src/commonSamples/kotlin/us/tractat/kuilt/otel/tap/Samples.kt#sampleLogTapHostAndPull -->
```kotlin
// The fabric the two peers meet over. An in-memory/loopback Loom is the
// simulator-and-CI case; swap it for a LAN (mDNS + WebSocket) or peer-to-peer
// (Network.framework) Loom to reach a real phone — the tap code below is unchanged.
val loom = InMemoryLoom()

// On the device: turn the opt-in tap on. It does nothing until called and is
// loopback-bound by default. Hold the host; close it to stop offering logs.
val host = installLogTap(loom, exporter, scope)

// In the test / CI harness: join the same session and pull the backlog —
// every line the device captured, in the device's order, with no duplicates.
val client = LogTapClient(loom.join(InMemoryTag("puller")), scope)
val logs: List<LogRecord> = client.pull()
```

`pull()` returns a point-in-time snapshot: the whole log so far, in the device's
order, with no duplicates — even across a reconnect. To watch lines arrive as
they're captured, `tail()` instead:

<!-- verbatim from kuilt-otel-tap/src/commonSamples/kotlin/us/tractat/kuilt/otel/tap/Samples.kt#sampleLogTapTail -->
```kotlin
val loom = InMemoryLoom()
// Join a device that is already hosting a tap and stream its logs live: each
// record is emitted once, in order, as it is captured. The flow replays
// everything already known on collection, then continues with new lines.
val client = LogTapClient(loom.join(InMemoryTag("tailer")), seamScope)
return client.tail()
```

The tap is **opt-in and off by default**, and `installLogTap` binds only the local
loopback interface unless you hand it a wider fabric. That loopback case *is* the
iOS-simulator and CI story: the app hosts on the device's own loopback, your test
joins on the same machine, and `pull()` hands back the log the simulator just
produced. Reach a real phone by changing only the `Loom` you pass — to mDNS +
WebSocket on the same Wi-Fi, or Network.framework (`appleNwLoom`) between Apple
devices with no shared Wi-Fi at all. Nothing else changes.

## In a test or CI job

The whole point is asserting on logs from an otherwise-unreachable device. Join,
pull, and assert — order and de-duplication come for free, so the assertions are
plain equality checks:

<!-- verbatim from kuilt-otel-tap/src/commonTest/kotlin/us/tractat/kuilt/otel/tap/LogTapConvergenceTest.kt#pullReconstructsBacklogInOrderWithoutDuplicates -->
```kotlin
val pulled = client.pull()

assertEquals(sent.map { it.recordId }, pulled.map { it.recordId }, "order preserved")
assertEquals(sent.size, pulled.size, "no duplicates")
assertEquals(sent.map { it.body }, pulled.map { it.body })
```

For the common patterns, add the `kuilt-otel-tap-test` module — published test
support you depend on from your own tests.

**Wait for a specific line** instead of pulling a fixed snapshot — `awaitLog`
tails until a record matches (or a bounded timeout elapses, failing with the
records that *did* arrive):

<!-- verbatim from kuilt-otel-tap-test/src/commonTest/kotlin/us/tractat/kuilt/otel/tap/test/LogAssertionsTest.kt#awaitLogReturnsTheFirstMatchingRecord -->
```kotlin
val match = tap.awaitLogBodyContaining(5.seconds, "ready to serve")
```

**Dump the device's logs only when a test fails** — `dumpingOnFailure` runs your
block and, if it throws, pulls and prints the device's logs (human-readable, then
as NDJSON) before re-throwing the *original* failure:

<!-- verbatim from kuilt-otel-tap-test/src/commonTest/kotlin/us/tractat/kuilt/otel/tap/test/LogAssertionsTest.kt#dumpingOnFailureDumpsThenRethrows -->
```kotlin
tap.dumpingOnFailure(emit = { dumped += it }) {
    throw AssertionError("deliberate test failure")
}
```

For a CI harness, `writeLogArtifact(records, sink)` writes one NDJSON file per
booted device, so a failed run carries each device's full log as a saved artifact.

### Merging several devices into one timeline

When a run boots more than one device, you often want the lines woven back into a
single ordered story — this phone's line 3, then that phone's line 1, and so on.
Wall-clock timestamps can't do that reliably: devices drift, and one may have been
offline. So pull the logs **stamped** — each line keeps a small ordering tag from
the device that produced it (who produced it, and where it sits relative to every
other device's lines) — and let a collector sort by that tag:

<!-- condensed from kuilt-otel-tap-test/src/commonTest/kotlin/us/tractat/kuilt/otel/tap/test/LogArtifactTest.kt#stampedArtifactsFromTwoDevicesMergeByRgaId -->

```kotlin
val stamped = client.pullStamped()                     // each record + its ordering tag
writeStampedLogArtifact(stamped, sink)                 // one file per device, as before
// then, across every device's file:
val merged = allStamped.sortedBy { it.rgaId }          // one cross-device order; each device's own lines stay in order
```

The tag starts with the `ReplicaId` you gave the device. Take what comes before the last `~` to
group lines by device. A device that lost its buffer starts a new tag and counts from the start, so its
new lines sort among its earlier ones.

The plain `pull()` and `writeLogArtifact` paths stay unchanged — the tag rides
*alongside* each record, so a single-device artifact is exactly as before.

## Going deeper

- **[Reaching into a device for its logs](https://github.com/tractat-us/kuilt/blob/main/docs/log-capture-and-extraction.md)**
  — the full story: how four pieces kuilt already ships become this feature, the
  one place a platform makes you look, and the reach from a simulator to a phone
  across the room.
- **[Observability](observability.md)** — the offline-first buffer the captured
  lines land in, shared with traces and metrics, and how all three reach a
  dashboard.
- **[Replicated Data — `Rga`](https://tractat-us.github.io/kuilt/guide/crdt-rga.html)**
  and **[Live Replication — `Quilter`](https://tractat-us.github.io/kuilt/guide/crdt-quilter.html)**
  — the ordered-sequence data type and the replicator that make a resend safe and
  in-order by construction.
- **[API reference](https://tractat-us.github.io/kuilt/api/)** — every type in
  `kuilt-otel-logging` and `kuilt-otel-tap`, with compiled examples.
