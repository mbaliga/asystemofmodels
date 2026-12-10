import SwiftUI
import AsomModels
import AsomEngine

// Models, consent, progress, Try and Ledger. Colours, fonts and spacing come only from HyleSeam. Fit and state are
// carried by text AND a glyph shape, never by colour (red/green never carry meaning).

private func bytesText(_ n: Int64) -> String {
    ByteCountFormatter.string(fromByteCount: n, countStyle: .file)
}

struct ModelsView: View {
    @ObservedObject private var controller = ModelsController.shared

    var body: some View {
        ScreenScaffold(title: AppScreen.models.title) {
            BodyText(AppScreen.models.marker)
            SecondaryText("This device: \(DeviceProbe.summary(controller.profile))")
            SecondaryText("Downloads run in the foreground, only after you tap Download, one ledger row per HTTP hop.")
            if let err = controller.catalogueError {
                BodyText(err)
            }
            ForEach(controller.items, id: \.entry.id) { item in
                // Value-based link: in the iPad split view a destination-closure link inside the detail column's stack
                // did not push (CI 2026-12-10); navigationDestination below resolves it in whichever stack hosts us.
                NavigationLink(value: ModelRoute(id: item.entry.id)) {
                    ModelRow(item: item, state: controller.state(item.entry.id))
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("model.\(item.entry.id)")
            }
        }
        .navigationDestination(for: ModelRoute.self) { ModelDetailView(modelId: $0.id) }
        .onAppear { controller.refresh() }
    }
}

struct ModelRoute: Hashable {
    let id: String
}

struct ModelRow: View {
    let item: OneClickItem
    let state: ModelState

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space1) {
            HStack(spacing: HyleSeam.space2) {
                Image(systemName: item.fit.ok ? "checkmark.circle" : "minus.circle")
                    .foregroundStyle(HyleSeam.textPrimary)
                    .accessibilityHidden(true)
                Text(item.entry.id)
                    .font(HyleSeam.font(.body))
                    .foregroundStyle(HyleSeam.textPrimary)
                if item.isStarter {
                    Text("[starter]")
                        .font(HyleSeam.font(.label))
                        .foregroundStyle(HyleSeam.textSecondary)
                }
            }
            SecondaryText(summaryLine)
            if item.entry.isThirdPartyBuild {
                SecondaryText("third-party build")
            }
            SecondaryText(item.fit.ok ? "fits this device" : "does not fit: \(item.fit.reasons.joined(separator: "; "))")
            SecondaryText(state.label)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(HyleSeam.space3)
        .overlay(RoundedRectangle(cornerRadius: HyleSeam.radius).stroke(HyleSeam.hairline, lineWidth: 1))
        .accessibilityElement(children: .combine)
    }

    private var summaryLine: String {
        let size = item.entry.files.first.map { bytesText($0.bytes) } ?? "?"
        return "\(size), \(item.entry.licence ?? "licence not listed"), \(item.entry.publisher ?? "publisher not listed")"
    }
}

/// Consent, progress, cancel, resume, evict and Load & verify for one model.
struct ModelDetailView: View {
    let modelId: String
    @ObservedObject private var controller = ModelsController.shared

    var body: some View {
        ScreenScaffold(title: modelId) {
            if let entry = controller.modelEntry(modelId), let file = entry.files.first,
               let item = controller.items.first(where: { $0.entry.id == modelId }) {
                consent(entry, file, item)
                actions(entry, file, item)
                verifySection(entry)
            } else {
                BodyText("This model is not in the catalogue.")
            }
        }
        .onAppear { controller.refresh() }
    }

    @ViewBuilder
    private func consent(_ entry: ModelEntry, _ file: ModelFile, _ item: OneClickItem) -> some View {
        BodyText("Before you download")
        SecondaryText("Size: \(bytesText(file.bytes))")
        SecondaryText("Licence: \(entry.licence ?? "not listed (CI-only test model)")")
        SecondaryText("Publisher: \(entry.publisher ?? "not listed")")
        if entry.isThirdPartyBuild {
            SecondaryText("third-party build: quantised by someone other than the model's author")
        }
        SecondaryText("Hosts: huggingface.co and the *.hf.co CDN. Nothing else is contacted.")
        SecondaryText(checksumSource(file))
        SecondaryText("Free storage: \(bytesText(controller.profile.freeStorageBytes))")
        SecondaryText(item.fit.ok ? "Fit: fits this device" : "Fit: does not fit: \(item.fit.reasons.joined(separator: "; "))")
        if controller.isWatch {
            SecondaryText("Watch fit is not validated against jetsam limits until a device run.")
        }
        Toggle(ModelsController.wifiLabel, isOn: $controller.wifiOnly)
            .font(HyleSeam.font(.body))
            .foregroundStyle(HyleSeam.textPrimary)
            .accessibilityIdentifier("consent.wifi")
        SecondaryText("On: cellular, expensive and constrained networks are all refused. Off: all three are allowed.")
    }

    private func checksumSource(_ file: ModelFile) -> String {
        switch file.shaSource {
        case "hashed": return "Checksum: sha-256 computed by us from the file, checked again after the download."
        case "hf-reported": return "Checksum: reported by Hugging Face (x-linked-etag), not computed by us."
        default: return "Checksum: sha-256 from the catalogue."
        }
    }

    @ViewBuilder
    private func actions(_ entry: ModelEntry, _ file: ModelFile, _ item: OneClickItem) -> some View {
        let state = controller.state(modelId)
        BodyText(state.label)
            .accessibilityIdentifier("status.\(modelId)")
        if case .downloading(let done, let total) = state {
            ProgressView(value: Double(done), total: Double(max(total, 1)))
                .accessibilityIdentifier("progress.\(modelId)")
            Button("Cancel") { controller.cancel(modelId) }
                .accessibilityIdentifier("cancel.\(modelId)")
        } else if state == .verified {
            Button("Remove from this device") { controller.evict(modelId) }
                .accessibilityIdentifier("evict.\(modelId)")
        } else {
            let resuming: Bool = { if case .partial = state { return true } else { return false } }()
            Button(resuming ? "Resume download (\(bytesText(file.bytes)))" : "Download (\(bytesText(file.bytes)))") {
                controller.download(entry)
            }
            .disabled(!item.fit.ok)
            .accessibilityIdentifier("download.\(modelId)")
            if resuming {
                Button("Discard partial download") { controller.evict(modelId) }
                    .accessibilityIdentifier("evict.\(modelId)")
            }
        }
    }

    @ViewBuilder
    private func verifySection(_ entry: ModelEntry) -> some View {
        if controller.state(modelId) == .verified {
            if controller.engineInfo.present {
                Button(controller.verifying ? "Verifying..." : "Load & verify") {
                    Task { await controller.loadAndVerify(entry) }
                }
                .disabled(controller.verifying)
                .accessibilityIdentifier("load.\(modelId)")
            } else {
                SecondaryText(controller.noEngineMessage)
            }
            if !controller.verifyLines.isEmpty {
                Text(controller.verifyLines.joined(separator: "\n"))
                    .font(HyleSeam.font(.small))
                    .foregroundStyle(HyleSeam.textSecondary)
                    .accessibilityIdentifier("conformance.result")
            }
        }
    }
}

struct TryView: View {
    @ObservedObject private var controller = ModelsController.shared
    @State private var prompt = ""

    var body: some View {
        ScreenScaffold(title: AppScreen.tryIt.title) {
            BodyText(AppScreen.tryIt.marker)
            if !controller.engineInfo.present {
                BodyText(controller.noEngineMessage)
                    .accessibilityIdentifier("try.absent")
                SecondaryText("Download still works: models you fetch are kept and verified for when an engine is present.")
            } else {
                TextField("Prompt", text: $prompt)
                    .font(HyleSeam.font(.body))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .padding(HyleSeam.space2)
                    .overlay(RoundedRectangle(cornerRadius: HyleSeam.radius).stroke(HyleSeam.hairlineStrong, lineWidth: 1))
                    .accessibilityIdentifier("try.prompt")
                HStack(spacing: HyleSeam.space3) {
                    Button("Generate") {
                        Task { await controller.runTry(prompt: prompt.isEmpty ? "Once upon a time" : prompt) }
                    }
                    .disabled(controller.generating)
                    .accessibilityIdentifier("try.run")
                    if controller.generating {
                        Button("Stop") { controller.stopTry() }
                            .accessibilityIdentifier("try.stop")
                    }
                }
                if let err = controller.tryError {
                    BodyText(err)
                        .accessibilityIdentifier("try.error")
                }
                if !controller.tryOutput.isEmpty {
                    ProvenanceBadge(kind: .local)
                    Text(controller.tryOutput)
                        .font(HyleSeam.font(.body))
                        .foregroundStyle(HyleSeam.textPrimary)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityIdentifier("try.output")
                    if controller.lastTokensPerSecond > 0 {
                        SecondaryText(String(format: "%.1f tok/s, on this device", controller.lastTokensPerSecond))
                    }
                }
            }
            #if os(iOS)
            MeshTryPanel()
            #endif
        }
    }
}

struct LedgerView: View {
    @ObservedObject private var controller = ModelsController.shared

    var body: some View {
        ScreenScaffold(title: AppScreen.ledger.title) {
            BodyText(AppScreen.ledger.marker)
            SecondaryText("Every network event is one row, written before the response body is read. Nothing else leaves this device.")
            let rows = controller.ledgerRows
            SecondaryText("\(rows.count) rows, \(rows.filter { $0.egress == .download }.count) download")
                .accessibilityIdentifier("ledger.count")
            ForEach(Array(rows.enumerated().reversed()), id: \.offset) { entry in
                let row = entry.element
                Text("\(row.status) \(row.servedProvider ?? "-") \(row.servedModel ?? "-") \(row.egress.rawValue) \(row.latencyMs) ms")
                    .font(HyleSeam.font(.small))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("ledger.row.\(entry.offset)")
            }
            #if os(iOS)
            MeshLedgerSection()
            #endif
        }
        .onAppear { controller.refresh() }
    }
}
