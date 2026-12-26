import SwiftUI
import SpikeKit

@main
struct SpikeApp: App {
    init() {
        // Auto-lock suspends the app, which freezes its coroutines and stops all console output —
        // and a suspended app is still "alive" in the process list, with no crash and no error. On
        // a long unattended run that is indistinguishable from the wedge #1860 is about: during
        // this probe's own bisect, a screen lock truncated a run at n≈7,000 and read exactly like
        // the field failure it was hunting. Holding the idle timer off removes a failure mode that
        // fakes the bug under investigation.
        UIApplication.shared.isIdleTimerDisabled = true
    }

    var body: some Scene {
        WindowGroup { ContentView() }
    }
}

/// One row in the pass/fail matrix, mirrored from the Kotlin `ScenarioResult`.
struct Row: Identifiable {
    let id: Int
    let name: String
    let glyph: String   // PASS / FAIL / SKIP
    let elapsedMs: Int64
    let detail: String

    var color: Color {
        switch glyph {
        case "PASS": return .green
        case "FAIL": return .red
        default: return .secondary
        }
    }
}

final class Model: ObservableObject {
    @Published var rows: [Row] = []
    @Published var log = "idle"
    @Published var report = ""
    @Published var running = false
    @Published var role = ""
    /// The current instruction for the human holding this phone (scenario 6 only). Empty = nothing to do.
    @Published var prompt = ""

    private let suite = ConnectivitySuite()
    private let otelProbe = OtelStallProbe()
    private let presenceProbe = PresenceCostProbe()
    private let stormProbe = StormCostProbe()
    private let stalledProbe = StalledPeerProbe()

    /// #1860 measurement. Unlike the connectivity scenarios this needs no second phone and no
    /// human — it times `Rga.insertAfter` against the whole exporter write turn and prints the
    /// curve. Every line goes to stdout so `devicectl --console` is the whole retrieval story;
    /// the on-screen log is a convenience for a run started by tapping.
    /// #2193 measurement — arms D/E/F/G decomposing what #2194's batched write turn left behind.
    /// Same retrieval story as the #1860 probe: every line goes to stdout for `devicectl --console`.
    func startOtelResidual() {
        guard !running else { return }
        self.role = "otel-residual"
        self.running = true
        self.rows = []
        self.report = ""
        self.log = "starting otel residual probe…"
        otelProbe.startResidual(onLine: { [weak self] line in
            print("[probe] " + line)
            DispatchQueue.main.async {
                guard let self else { return }
                self.log = line + "\n" + self.log
                if line.hasPrefix("===PROBE-END===") { self.running = false }
            }
        })
    }

    /// #4390 measurement: what one presence statement costs to sign and to check. One phone, no partner.
    func startPresenceCost() {
        guard !running else { return }
        self.role = "presence-cost"
        self.running = true
        self.log = "starting presence cost probe…"
        presenceProbe.start(onLine: { [weak self] line in
            print("[probe] " + line)
            DispatchQueue.main.async {
                guard let self else { return }
                self.log = line + "\n" + self.log
                if line.hasPrefix("===PROBE-END===") { self.running = false }
            }
        })
    }

    /// #4530 measurement: what a host signs when its own link drops and comes back. One phone, no partner.
    func startStormCost() {
        guard !running else { return }
        begin("storm-cost")
        stormProbe.start(onLine: sink)
    }

    /// #4368 measurement: `stall-send` broadcasts, `stall-read` is stopped from outside by `stalled-reader.sh`.
    func startStalled(role: String, frame: Int32, gap: Int32, seconds: Int32) {
        guard !running else { return }
        begin("stall-" + role)
        stalledProbe.start(role: role, frameBytes: frame, gapMs: gap, seconds: seconds, onLine: sink)
    }

    private func begin(_ role: String) {
        self.role = role
        self.running = true
        self.log = "starting \(role)…"
    }

    private func sink(_ line: String) {
        print("[probe] " + line)
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.log = line + "\n" + String(self.log.prefix(4_000))
            if line.hasPrefix("===PROBE-END===") { self.running = false }
        }
    }

    func startOtelProbe(recover: Bool = false) {
        guard !running else { return }
        self.role = recover ? "otel-probe-recover" : "otel-probe"
        self.running = true
        self.rows = []
        self.report = ""
        self.log = "starting otel probe (\(self.role))…"
        let sink: (String) -> Void = { [weak self] line in
            print("[probe] " + line)
            DispatchQueue.main.async {
                guard let self else { return }
                self.log = line + "\n" + self.log
                if line.hasPrefix("===PROBE-END===") { self.running = false }
            }
        }
        if recover { otelProbe.startRecover(onLine: sink) } else { otelProbe.start(onLine: sink) }
    }

    func start(role: String) {
        guard !running else { return }
        self.role = role
        self.running = true
        self.rows = []
        self.report = ""
        self.prompt = ""
        self.log = "starting \(role)…"
        suite.start(
            role: role,
            onLog: { [weak self] line in
                print("[suite] " + line) // stdout for `devicectl --console` (Mac-tethered harness)
                DispatchQueue.main.async {
                    guard let self else { return }
                    self.log = line + "\n" + self.log
                }
            },
            onScenario: { [weak self] r in
                DispatchQueue.main.async {
                    guard let self else { return }
                    self.rows.append(Row(id: Int(r.id), name: r.name, glyph: r.glyph, elapsedMs: r.elapsedMs, detail: r.detail))
                }
            },
            onPrompt: { [weak self] text in
                print("[suite] SAY | " + text)
                DispatchQueue.main.async {
                    guard let self else { return }
                    self.prompt = text
                }
            },
            onComplete: { [weak self] text in
                // Emit the full report to stdout, fenced, so the harness can extract it verbatim.
                print("[suite] ===REPORT-BEGIN===")
                print(text)
                print("[suite] ===REPORT-END===")
                DispatchQueue.main.async {
                    guard let self else { return }
                    self.report = text
                    self.running = false
                    self.prompt = ""
                }
            }
        )
    }
}

struct ContentView: View {
    @StateObject private var model = Model()

    var body: some View {
        VStack(spacing: 12) {
            Text("kuilt-nw connectivity suite").font(.headline)
            Text("two phones · one Host · one Join · texts the report back")
                .font(.caption).foregroundStyle(.secondary).multilineTextAlignment(.center)

            HStack(spacing: 16) {
                Button("Host") { model.start(role: "host") }
                    .buttonStyle(.borderedProminent).disabled(model.running)
                Button("Join") { model.start(role: "join") }
                    .buttonStyle(.borderedProminent).disabled(model.running)
            }
            // #1467 diagnostic: run ONLY scenario 4, with no earlier scenario having left a
            // listener/browser alive — isolates accumulated state from the service type itself.
            HStack(spacing: 16) {
                Button("Host · S4 only") { model.start(role: "host-s4") }
                    .buttonStyle(.bordered).disabled(model.running)
                Button("Join · S4 only") { model.start(role: "join-s4") }
                    .buttonStyle(.bordered).disabled(model.running)
            }
            // #1712 gate: run ONLY scenario 6 — the operator-driven airplane-mode outage. Unlike the
            // battery, the button here PICKS THE ROLE: Join is the phone that goes offline, Host is the
            // phone that stays up. Whoever taps Join does the toggling.
            HStack(spacing: 16) {
                Button("Host · S6 stay up") { model.start(role: "host-s6") }
                    .buttonStyle(.bordered).disabled(model.running)
                Button("Join · S6 go offline") { model.start(role: "join-s6") }
                    .buttonStyle(.bordered).disabled(model.running)
            }
            // #1637 repro: run ONLY scenario 7 — one airplane-mode blip held 10-30s, the band where a
            // joiner's link dies but the host never notices. Same role convention as S6: Join is the
            // phone that goes offline. EXPECTED TO FAIL until #1637 is fixed — that FAIL is the point.
            HStack(spacing: 16) {
                Button("Host · S7 stay up") { model.start(role: "host-s7") }
                    .buttonStyle(.bordered).disabled(model.running)
                Button("Join · S7 go offline") { model.start(role: "join-s7") }
                    .buttonStyle(.bordered).disabled(model.running)
            }
            // #1860 measurement — one phone, no partner, no human at a toggle.
            HStack(spacing: 16) {
                Button("otel probe · grow") { model.startOtelProbe() }
                    .buttonStyle(.bordered).disabled(model.running)
                Button("otel probe · recover") { model.startOtelProbe(recover: true) }
                    .buttonStyle(.bordered).disabled(model.running)
            }
            // #2193 measurement — the post-#2194 residual, decomposed. Also one phone, no partner.
            HStack(spacing: 16) {
                Button("otel probe · residual") { model.startOtelResidual() }
                    .buttonStyle(.bordered).disabled(model.running)
            }
            if model.running {
                HStack(spacing: 8) { ProgressView(); Text("running \(model.role)…").font(.caption) }
            }

            // The operator banner. Deliberately the loudest thing on screen while it is non-empty: the
            // person is holding two phones in a lift, and a missed instruction is a wasted run.
            if !model.prompt.isEmpty {
                Text(model.prompt)
                    .font(.body.bold())
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
                    .padding(12)
                    .background(Color.orange.opacity(0.25))
                    .overlay(RoundedRectangle(cornerRadius: 10).stroke(Color.orange, lineWidth: 2))
                    .accessibilityAddTraits(.isHeader)
            }

            // Pass/fail matrix
            VStack(spacing: 4) {
                ForEach(model.rows) { r in
                    HStack(alignment: .top, spacing: 8) {
                        Text(r.glyph).font(.caption.bold().monospaced())
                            .foregroundStyle(r.color).frame(width: 44, alignment: .leading)
                        VStack(alignment: .leading, spacing: 1) {
                            Text("\(r.id). \(r.name)").font(.footnote.bold())
                            Text(r.detail).font(.caption2).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Text(fmt(r.elapsedMs)).font(.caption2.monospaced()).foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 2)
                    Divider()
                }
            }

            // Shareable report
            if !model.report.isEmpty {
                HStack(spacing: 12) {
                    ShareLink(item: model.report) { Label("Share report", systemImage: "square.and.arrow.up") }
                    Button {
                        UIPasteboard.general.string = model.report
                    } label: { Label("Copy", systemImage: "doc.on.doc") }
                }
                .font(.footnote)
            }

            Divider()
            ScrollView {
                Text(model.log)
                    .font(.system(.caption2, design: .monospaced))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .textSelection(.enabled)
            }
        }
        .padding()
        .onAppear {
            // Harness drive: launch args `host`/`join` auto-start the battery headlessly.
            // The `-s4` variants run scenario 4 alone (#1467 diagnostic), `-s6` runs the
            // operator-driven local-fabric gate (#1712) and `-s7` the sub-timeout-blip repro
            // (#1637); check the suffixed forms FIRST, since `contains` is exact-match and
            // "host-s4" must not fall through to the full battery. `-s6`/`-s7` still need a human
            // at the Airplane Mode toggle — the launch arg only starts them.
            let args = ProcessInfo.processInfo.arguments
            // `otel-probe-recover` must be tested BEFORE `otel-probe`: `contains` is exact-match
            // per element, but the recover launch passes both-looking args nowhere near each
            // other only by convention, and ordering the specific case first is the same
            // discipline the `-s4`/`-s6` variants above already needed.
            // Numbers for the stalled-reader roles, e.g. `stall-send frame=65536 gap=100 seconds=120`.
            func number(_ name: String, _ standard: Int32) -> Int32 {
                args.first { $0.hasPrefix(name + "=") }.flatMap { Int32($0.dropFirst(name.count + 1)) } ?? standard
            }
            if let stall = args.first(where: { $0 == "stall-send" || $0 == "stall-read" }) {
                model.startStalled(
                    role: String(stall.dropFirst("stall-".count)),
                    frame: number("frame", stall == "stall-send" ? 65_536 : 0), gap: number("gap", 100), seconds: number("seconds", 120)
                )
            }
            else if args.contains("storm-cost") { model.startStormCost() }
            else if args.contains("presence-cost") { model.startPresenceCost() }
            else if args.contains("otel-residual") { model.startOtelResidual() }
            else if args.contains("otel-probe-recover") { model.startOtelProbe(recover: true) }
            else if args.contains("otel-probe") { model.startOtelProbe() }
            // #2488: not a scenario — advertises a PINNED Bonjour name so an operator holding that
            // name from another host forces the `… (2)` rename this build's handler is meant to see.
            else if args.contains("rename-probe") { model.start(role: "rename-probe") }
            else if args.contains("host-s4") { model.start(role: "host-s4") }
            else if args.contains("join-s4") { model.start(role: "join-s4") }
            else if args.contains("host-s6") { model.start(role: "host-s6") }
            else if args.contains("join-s6") { model.start(role: "join-s6") }
            else if args.contains("host-s7") { model.start(role: "host-s7") }
            else if args.contains("join-s7") { model.start(role: "join-s7") }
            else if args.contains("host") { model.start(role: "host") }
            else if args.contains("join") { model.start(role: "join") }
        }
    }

    private func fmt(_ ms: Int64) -> String {
        ms >= 1000 ? String(format: "%.1fs", Double(ms) / 1000.0) : "\(ms)ms"
    }
}
