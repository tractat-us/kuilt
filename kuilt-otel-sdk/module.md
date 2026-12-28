# Module kuilt-otel-sdk

Bridge an app's existing OpenTelemetry setup into kuilt's offline-first
telemetry buffer — on the JVM and Android.

Four optional, additive pieces, all for apps that already run OpenTelemetry:

- `OtelSdkTraceContextProvider` lets kuilt's log capture follow your tracing
  sampler: logs emitted inside a sampled span are kept and stamped with their
  trace and span id, so logs and spans line up. Whether logs outside a trace
  are kept is your capture-config choice.
- `KuiltLogRecordExporter` is an OpenTelemetry SDK log exporter: point your
  existing log pipeline at it and every record also lands in kuilt's durable,
  extractable buffer — without adopting kuilt's own capture edge.
- `KuiltMetricExporter` is its metric twin: register it on a metric reader of
  its own and every counter, gauge and histogram also lands in the same durable
  buffer. It asks the SDK for **delta** temporality on counters and histograms,
  because kuilt adds each interval to what it already holds, and for
  **cumulative** on UpDownCounters, so the gauge each becomes holds the current
  level rather than the last interval's change. Your own OTLP exporter, on its
  own reader, keeps whatever it asked for.

  Histograms arrive as **exponential** histograms, because the bridge asks the
  SDK for them at the scale kuilt keeps its sketches at, and each interval's
  bucket counts are added to the series. Four things are dropped with a
  warning, while the rest of the export lands:

  - an explicit-bucket histogram, which reaches the bridge only when one of
    your Views asks for it;
  - a histogram that arrives cumulative;
  - one whose values spread so wide that the SDK lowered its scale below
    kuilt's (raise `maxBuckets` if that is normal for you);
  - a summary.
- `KuiltSpanExporter` does the same for traces: give it a span processor of its
  own and every sampled span also lands in the durable buffer. It keeps the ids,
  the parent, the name, the kind, the times, the status and the attributes (as
  text). A buffered span has no place for **events**, **links** or **trace
  state**, so the span lands without them. That includes the stack trace
  `recordException` adds. The first loss of each kind logs a warning. The
  resource and the instrumentation scope are not kept either.

None is required for kuilt telemetry; off the JVM there is nothing here. What
the metric bridge sends a collector, and where kuilt fits on a server, is in the
`kuilt-otel` module documentation.
