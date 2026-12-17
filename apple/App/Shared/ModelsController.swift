import SwiftUI
import AsomModels
import AsomEngine

/// Per-model download state shown by the Models screen. `label` is also the text the UI tests read.
enum ModelState: Equatable {
    case notInstalled
    case partial(Int64)
    case downloading(Int64, Int64)
    case verified
    case failed(String)

    var label: String {
        switch self {
        case .notInstalled: return "Not installed"
        case .partial(let n): return "Partial download, \(ByteCountFormatter.string(fromByteCount: n, countStyle: .file)) kept: resume"
        case .downloading(let d, let t):
            let pct = t > 0 ? Int(d * 100 / t) : 0
            return "Downloading \(pct)%"
        case .verified: return "VERIFIED"
        case .failed(let why): return "REFUSED: \(why)"
        }
    }

    var isDownloading: Bool {
        if case .downloading = self { return true }
        return false
    }
}

/// One owner of: the bundled catalogue, the device profile, downloads, the on-device ledger and the engine.
/// No server on Apple (OD-S2-1). The only egress is a model download the owner started, one ledger row per hop.
@MainActor
final class ModelsController: ObservableObject {
    static let shared = ModelsController()

    static let absentMessage = "No local engine in this build"
    static let watchUnavailableMessage = "Local inference on Apple Watch is not available in this build (S2-W1)"

    let layout = ModelLayout(root: ModelLayout.defaultRoot())
    let ledger = AsomLedger(fileUrl: AsomLedger.defaultFileUrl())
    /// On a simulator the decode threads share the host's few cores with the app's own main thread and the UI-test runner; with every core taken the app
    /// stopped answering accessibility queries during Load & verify (CI job 154498910737, iPad). Leave one core free there. Devices keep the engine's own choice.
    private static let engineThreads: Int32? = {
        #if targetEnvironment(simulator)
        return Int32(max(1, ProcessInfo.processInfo.activeProcessorCount - 1))
        #else
        return nil
        #endif
    }()
    let engine = AsomLlama(config: AsomEngineConfig(nThreads: ModelsController.engineThreads))

    @Published private(set) var items: [OneClickItem] = []
    @Published private(set) var profile: DeviceProfile
    @Published private(set) var states: [String: ModelState] = [:]
    @Published private(set) var catalogueError: String?
    @Published private(set) var ledgerRows: [RouteRecord] = []
    @Published private(set) var loadedModelId: String?
    @Published private(set) var verifyLines: [String] = []
    @Published private(set) var verifying = false
    @Published private(set) var generating = false
    @Published private(set) var tryOutput = ""
    @Published private(set) var tryError: String?
    @Published private(set) var lastTokensPerSecond: Double = 0
    @Published var wifiOnly: Bool {
        didSet { UserDefaults.standard.set(wifiOnly, forKey: Self.wifiKey) }
    }

    private static let wifiKey = "asomWifiOnly"
    private var catalogue: Catalogue?
    private var tokens: [String: CancelToken] = [:]
    private var lastProgress: [String: Int64] = [:]

    private init() {
        let stored = UserDefaults.standard.object(forKey: Self.wifiKey) as? Bool
        wifiOnly = stored ?? true
        profile = DeviceProbe.profile(modelsRoot: ModelLayout.defaultRoot())
        loadCatalogue()
        refresh()
    }

    // MARK: flags (DEBUG only, never in Release)

    /// CI-only models (stories15m, stories260k) are offered only in a DEBUG build launched with -asomAllowCiOnly YES.
    static var allowCiOnly: Bool {
        #if DEBUG
        return UserDefaults.standard.bool(forKey: "asomAllowCiOnly")
        #else
        return false
        #endif
    }

    /// DEBUG only: -asomTamperModel <id> flips the pinned sha256 of that model in memory so the E2E can prove that a
    /// file that does not match the catalogue is refused.
    private static var tamperModelId: String? {
        #if DEBUG
        return UserDefaults.standard.string(forKey: "asomTamperModel")
        #else
        return nil
        #endif
    }

    /// 99 on a device (Metal; the engine forces CPU on simulators and watchOS regardless), 0 elsewhere.
    private static var gpuLayers: Int32 {
        #if targetEnvironment(simulator) || os(watchOS)
        return 0
        #else
        return 99
        #endif
    }

    static var isSimulator: Bool {
        #if targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }

    // MARK: catalogue

    private func loadCatalogue() {
        guard let url = Bundle.main.url(forResource: "catalogue.starter.v1", withExtension: "json") else {
            catalogueError = "catalogue.starter.v1.json is not in the app bundle"
            return
        }
        do {
            let data = try Data(contentsOf: url)
            var cat = try Catalogue.parse(data)
            if let tamper = Self.tamperModelId {
                let flipped = String(repeating: "0", count: 64)
                cat = Catalogue(version: cat.version, updatedAt: cat.updatedAt, providers: cat.providers,
                                models: cat.models.map { $0.id == tamper ? $0.replacingFirstFileSha256(flipped) : $0 })
            }
            catalogue = cat
        } catch {
            catalogueError = "catalogue could not be read: \(error)"
        }
    }

    /// Re-reads the profile (free storage changes), the list, the per-model states and the ledger.
    func refresh() {
        profile = DeviceProbe.profile(modelsRoot: layout.root)
        if let cat = catalogue {
            items = OneClickCatalogue.list(cat, profile, includeCiOnly: Self.allowCiOnly)
        }
        let store = ModelStore(layout: layout)
        for item in items {
            let id = item.entry.id
            if states[id]?.isDownloading == true { continue }
            if store.isVerified(item.entry) {
                states[id] = .verified
            } else if case .failed = state(id) {
                continue // keep the refusal visible until the owner acts
            } else {
                let part = store.partialBytes(id)
                states[id] = part > 0 ? .partial(part) : .notInstalled
            }
        }
        ledgerRows = ledger.readAll()
    }

    func state(_ id: String) -> ModelState { states[id] ?? .notInstalled }

    func modelEntry(_ id: String) -> ModelEntry? { items.first { $0.entry.id == id }?.entry }

    var starter: OneClickItem? { items.first { $0.isStarter } }

    var engineInfo: EngineInfo { engine.info }

    var isWatch: Bool { profile.deviceClass == "watch" }

    /// The text Try shows instead of a prompt when there is no engine.
    var noEngineMessage: String { isWatch ? Self.watchUnavailableMessage : Self.absentMessage }

    // MARK: download

    func download(_ entry: ModelEntry) {
        let id = entry.id
        guard tokens[id] == nil, let total = entry.files.first?.bytes else { return }
        let token = CancelToken()
        tokens[id] = token
        let store = ModelStore(layout: layout)
        states[id] = .downloading(store.partialBytes(id), total)
        let downloader = ModelDownloader(ledger: ledger, wifiOnly: wifiOnly)
        let layout = self.layout
        Task { [weak self] in
            let result = await downloader.download(entry: entry, layout: layout, cancel: token) { done, total in
                Task { @MainActor in self?.progress(id, done, total) }
            }
            self?.finishDownload(entry, result)
        }
    }

    private func progress(_ id: String, _ done: Int64, _ total: Int64) {
        guard tokens[id] != nil else { return }
        let step = max(total / 200, 1)
        if let last = lastProgress[id], done - last < step, done != total { return }
        lastProgress[id] = done
        states[id] = .downloading(done, total)
    }

    private func finishDownload(_ entry: ModelEntry, _ result: DownloadResult) {
        let id = entry.id
        tokens[id] = nil
        lastProgress[id] = nil
        let store = ModelStore(layout: layout)
        switch result {
        case .ok:
            states[id] = .verified
        case .hashMismatch(let expected, let actual):
            states[id] = .failed("checksum mismatch (expected \(expected.prefix(8)), got \(actual.prefix(8))); file deleted")
        case .sizeMismatch(let expected, let actual):
            states[id] = .failed("size mismatch (expected \(expected) bytes, got \(actual)); file deleted")
        case .hostRefused(let host, let reason):
            states[id] = .failed("host \(host.isEmpty ? "(none)" : host): \(reason)")
        case .http(let code):
            if code == 0 {
                let part = store.partialBytes(id)
                states[id] = part > 0 ? .partial(part) : .failed("network error, nothing received")
            } else {
                states[id] = .failed("HTTP \(code)")
            }
        case .insufficientStorage(let needed, let free):
            states[id] = .failed("not enough free storage (needs \(needed) bytes, \(free) free)")
        case .cancelled:
            let part = store.partialBytes(id)
            states[id] = part > 0 ? .partial(part) : .notInstalled
        case .ledgerUnavailable(let why):
            states[id] = .failed("ledger unavailable, download blocked (\(why))")
        }
        refresh()
    }

    func cancel(_ id: String) {
        tokens[id]?.cancel()
    }

    func evict(_ id: String) {
        tokens[id]?.cancel()
        if loadedModelId == id {
            Task { await engine.unload() }
            loadedModelId = nil
        }
        try? ModelStore(layout: layout).evict(id)
        states[id] = .notInstalled
        refresh()
    }

    /// Wi-Fi-only label on the consent screen; the toggle sets three network-access flags together (see NetworkPolicy).
    static let wifiLabel = "Wi-Fi only (cellular off)"

    // MARK: engine

    func suspendGPU() {
        let engine = self.engine
        Task { await engine.suspendGPU() }
    }

    private func load(_ entry: ModelEntry) async throws {
        guard let file = entry.files.first, let kv = file.kvBytesPerToken else { throw AsomEngineError.modelAbsent }
        if loadedModelId == entry.id { return }
        await engine.unload()
        try await engine.load(
            path: layout.weights(entry.id), bytes: UInt64(file.bytes), kvBytesPerToken: UInt64(kv),
            nCtx: Int32(AsomModels.RamRule.classNCtx(profile.deviceClass)), nGpuLayers: Self.gpuLayers)
        loadedModelId = entry.id
    }

    /// Loads the model and runs the Swift EngineConformance twin (C2, C3, C7). SIMULATOR is printed under a simulator.
    func loadAndVerify(_ entry: ModelEntry) async {
        verifying = true
        defer { verifying = false }
        verifyLines = []
        let info = engine.info
        guard info.present else {
            verifyLines = ["engine: absent (backend \(info.backend))", noEngineMessage]
            return
        }
        do {
            loadedModelId = nil
            try await load(entry)
        } catch {
            verifyLines = ["load failed: \(error)"]
            return
        }
        let results = await EngineConformance.run(engine: engine, options: ConformanceOptions(instruct: false, only: ["C2", "C3", "C7"]))
        let stats = await engine.stats()
        var lines = [
            "engine \(info.name) commit \(info.engineCommit.prefix(9)) backend \(stats.backend)\(Self.isSimulator ? " SIMULATOR" : "")",
            String(format: "tok/s %.1f, first token %.0f ms", stats.lastTokensPerSecond, stats.lastTimeToFirstTokenMs),
        ]
        lastTokensPerSecond = stats.lastTokensPerSecond
        for r in results where r.status != .skipped {
            lines.append("\(r.id) \(r.status.rawValue) \(r.detail)")
        }
        let ok = results.filter { $0.status != .skipped }.allSatisfy { $0.status == .pass }
        lines.append(ok ? "conformance PASS" : "conformance FAIL")
        verifyLines = lines
    }

    /// Try: streams tokens from the loaded (or first verified) model. LOCAL: nothing leaves the device.
    func runTry(prompt: String) async {
        tryError = nil
        tryOutput = ""
        guard engine.info.present else {
            tryError = noEngineMessage
            return
        }
        let loadedEntry: ModelEntry? = loadedModelId.flatMap { modelEntry($0) }
        let verifiedEntry: ModelEntry? = items.first(where: { state($0.entry.id) == .verified })?.entry
        guard let entry = loadedEntry ?? verifiedEntry else {
            tryError = "Download and verify a model first (Models)."
            return
        }
        generating = true
        defer { generating = false }
        do {
            try await load(entry)
        } catch {
            tryError = "load failed: \(error)"
            return
        }
        let started = Date()
        let stream: AsyncThrowingStream<String, Error>
        if entry.ciOnly {
            stream = await engine.generate(prompt: prompt, params: GenParams(maxTokens: 64, temperature: 0, seed: 1))
        } else {
            stream = await engine.chat(messages: [ChatMessage(role: "user", content: prompt)],
                                       params: GenParams(maxTokens: 128, temperature: 0.7))
        }
        do {
            for try await piece in stream { tryOutput += piece }
        } catch let e as AsomEngineError where e == .cancelled {
            // stopped by the owner
        } catch {
            tryError = "\(error)"
        }
        let stats = await engine.stats()
        lastTokensPerSecond = stats.lastTokensPerSecond
        let millis = Int64(Date().timeIntervalSince(started) * 1000)
        do {
            try ledger.recordLocal(modelId: entry.id, tokensIn: Int64(stats.lastPromptTokens),
                                   tokensOut: Int64(stats.lastGeneratedTokens), latencyMs: millis,
                                   status: tryError == nil ? 200 : 500)
        } catch {
            tryError = (tryError.map { $0 + "; " } ?? "") + "ledger unavailable: \(error)"
        }
        refresh()
    }

    func stopTry() {
        let engine = self.engine
        Task { await engine.cancel() }
    }

    // MARK: DEBUG auto-run (the Apple Watch simulator has no XCUITest target)

    /// -asomAutoRun <modelId> (DEBUG only): download, verify, load, run "Once upon a time" and print one
    /// ASOM_E2E_RESULT line to stderr. The watch-e2e CI job reads it through `simctl launch --console`.
    func autoRunIfRequested() async {
        #if DEBUG
        guard let id = UserDefaults.standard.string(forKey: "asomAutoRun"), Self.allowCiOnly else { return }
        guard let entry = modelEntry(id) else {
            Self.emit("ASOM_E2E_RESULT {\"model\":\"\(id)\",\"error\":\"model not in the list\"}")
            return
        }
        // DEBUG-only fit-gate bypass: the UI disables Download when the fit is not ok, but this hook calls download()
        // directly. The fit result is recorded in the result JSON so the log shows what was bypassed.
        let fitItem = items.first(where: { $0.entry.id == id })
        let fitOk = fitItem?.fit.ok ?? false
        let fitReasons = fitItem?.fit.reasons ?? []
        download(entry)
        while state(id).isDownloading || tokens[id] != nil { try? await Task.sleep(nanoseconds: 500_000_000) }
        let verified = state(id) == .verified
        if verified { await loadAndVerify(entry) }
        if verified, engine.info.present { await runTry(prompt: "Once upon a time") }
        refresh()
        let downloadRows = ledgerRows.filter { $0.egress == .download }.map { "\($0.status) \($0.servedProvider ?? "")" }
        let json: [String: Any] = [
            "model": id,
            "state": state(id).label,
            "enginePresent": engine.info.present,
            "engineBackend": engine.info.backend,
            "verifyLines": verifyLines,
            "tryChars": tryOutput.count,
            "tryError": tryError ?? "",
            "downloadRows": downloadRows,
            "simulator": Self.isSimulator,
            "fitOk": fitOk,
            "fitReasons": fitReasons,
            "fitGateBypassed": !fitOk,
        ]
        if let data = try? JSONSerialization.data(withJSONObject: json, options: [.sortedKeys]),
           let text = String(data: data, encoding: .utf8) {
            Self.emit("ASOM_E2E_RESULT " + text)
        }
        Self.emit("ASOM_E2E_DONE")
        #endif
    }

    #if DEBUG
    private static func emit(_ line: String) {
        FileHandle.standardError.write(Data((line + "\n").utf8))
    }
    #endif
}
