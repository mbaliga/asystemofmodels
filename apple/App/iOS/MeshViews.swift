// The iPhone and iPad requester screens (s3-apple-app): Devices (switch, pairing, the ordered provider list), the "Use my devices" panel of Try, the mesh section
// of Ledger and the requester line of Status. Placeholder-functional, all colours and fonts through HyleSeam. Meaning is carried by a glyph AND a word, never by
// colour (the owner is colourblind). Foreground only: nothing here dials by itself.
import AsomMeshCore
import SwiftUI
import UIKit

// MARK: capture blur

/// The pairing code is blurred while the screen is being recorded, mirrored or captured, and while the app is not active (the app switcher snapshot).
struct CaptureBlur: ViewModifier {
    @Environment(\.scenePhase) private var phase
    @State private var captured = CaptureBlur.isCaptured()

    static func isCaptured() -> Bool {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        return scene?.screen.isCaptured ?? false
    }

    func body(content: Content) -> some View {
        content
            .blur(radius: (captured || phase != .active) ? 14 : 0)
            .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in captured = CaptureBlur.isCaptured() }
            .accessibilityHidden(captured)
    }
}

extension View {
    func blurWhenCaptured() -> some View { modifier(CaptureBlur()) }
}

// MARK: Devices

struct MeshDevicesView: View {
    @ObservedObject private var mesh = MeshController.shared
    @State private var askConsent = false
    @State private var scanning = false

    private var switchBinding: Binding<Bool> {
        Binding(
            get: { mesh.meshOn },
            set: { on in
                if !on { mesh.turnOff() } else if mesh.consented { mesh.turnOn() } else { askConsent = true }
            }
        )
    }

    /// iOS only: the shared AppScreen.devices.marker stays the S2 text, which the watch still shows.
    static let marker = "Use my devices lets this device borrow your other devices"

    var body: some View {
        ScreenScaffold(title: AppScreen.devices.title) {
            BodyText(MeshDevicesView.marker)
            Toggle(isOn: switchBinding) {
                Text("Use my devices")
                    .font(HyleSeam.font(.title))
                    .foregroundStyle(HyleSeam.textPrimary)
            }
            .accessibilityIdentifier("mesh.switch")
            SecondaryText(MeshCopy.amendment3)
                .accessibilityIdentifier("mesh.amendment3")
            if let m = mesh.message {
                BodyText("\u{25B2} \(m)").accessibilityIdentifier("mesh.message")
            }
            if mesh.meshOn {
                PairingSection(scanning: $scanning)
                ProviderListSection()
                MeshNotes()
            } else {
                SecondaryText("Everything else is off. No key is made and nothing is opened until you turn this on.")
                    .accessibilityIdentifier("mesh.off.note")
            }
            SecondaryText("Badge legend")
            BadgeLegend()
        }
        .sheet(isPresented: $askConsent) {
            ConsentSheet(onYes: { askConsent = false; mesh.turnOn() }, onCancel: { askConsent = false })
        }
        .sheet(isPresented: $scanning) {
            QrScannerSheet(onFound: { text in mesh.inspect(text) })
        }
        .onAppear { mesh.refresh() }
    }
}

struct ConsentSheet: View {
    let onYes: () -> Void
    let onCancel: () -> Void

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: HyleSeam.space3) {
                    BodyText(MeshCopy.amendment3)
                    SecondaryText(MeshCopy.localNetworkNote)
                    Button("I understand, turn on", action: onYes)
                        .accessibilityIdentifier("mesh.consent.yes")
                    Button("Cancel", action: onCancel)
                        .accessibilityIdentifier("mesh.consent.cancel")
                }
                .padding(HyleSeam.space4)
            }
            .background(HyleSeam.background)
            .navigationTitle("Use my devices")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}

private struct PairingSection: View {
    @ObservedObject private var mesh = MeshController.shared
    @Binding var scanning: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space3) {
            BodyText("Pair a device")
            SecondaryText("On the other device, show its pairing link (a QR code and text). Scan the QR code here, or paste the text. This device shows a six digit code: read it out on the other device.")
            switch mesh.stage {
            case .idle, .failed:
                entry
                if case let .failed(why) = mesh.stage {
                    BodyText("\u{25B2} \(why)").accessibilityIdentifier("mesh.pair.failed")
                }
            case let .preview(name, endpoints):
                BodyText("Connect to \(name)?").accessibilityIdentifier("mesh.connect.title")
                SecondaryText("This device will connect to: \(endpoints.joined(separator: ", ")). The name is the other device's own word.")
                HStack(spacing: HyleSeam.space3) {
                    Button("Connect") { mesh.connect() }.accessibilityIdentifier("mesh.connect.yes")
                    Button("Cancel") { mesh.dismissPairing() }.accessibilityIdentifier("mesh.connect.no")
                }
            case let .dialing(name):
                BodyText("Connecting to \(name) ...").accessibilityIdentifier("mesh.pair.dialing")
            case let .sas(code, name, approved):
                SecondaryText("Type this code on \(name):")
                Text(code)
                    .font(HyleSeam.font(.title))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .accessibilityIdentifier("mesh.sas")
                    .blurWhenCaptured()
                if approved {
                    BodyText("\u{25C6} Waiting for the other device ...").accessibilityIdentifier("mesh.pair.waiting")
                } else {
                    SecondaryText("Approve here only when the other device accepted this code.")
                    HStack(spacing: HyleSeam.space3) {
                        Button("Approve") { mesh.approve() }.accessibilityIdentifier("mesh.sas.approve")
                        Button("Decline") { mesh.decline() }.accessibilityIdentifier("mesh.sas.decline")
                    }
                }
            case let .done(name):
                BodyText("\u{25CF} Paired with \(name)").accessibilityIdentifier("mesh.pair.done")
                Button("OK") { mesh.dismissPairing() }.accessibilityIdentifier("mesh.pair.ok")
            }
        }
    }

    private var entry: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space2) {
            HStack(spacing: HyleSeam.space3) {
                Button("Scan") { scanning = true }.accessibilityIdentifier("mesh.scan")
                PasteButton(payloadType: String.self) { strings in
                    if let s = strings.first { DispatchQueue.main.async { mesh.inspect(s) } }
                }
            }
            TextField("Paste a pairing link", text: $mesh.linkText)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled(true)
                .keyboardType(.asciiCapable)
                .font(HyleSeam.font(.body))
                .foregroundStyle(HyleSeam.textPrimary)
                .padding(HyleSeam.space2)
                .overlay(RoundedRectangle(cornerRadius: HyleSeam.radius).stroke(HyleSeam.hairlineStrong, lineWidth: 1))
                .submitLabel(.go)
                .onSubmit { mesh.inspect(mesh.linkText) }
                .accessibilityIdentifier("mesh.link.field")
            Button("Check link") { mesh.inspect(mesh.linkText) }
                .accessibilityIdentifier("mesh.link.check")
        }
    }
}

private struct ProviderListSection: View {
    @ObservedObject private var mesh = MeshController.shared

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space3) {
            BodyText("Your devices, in the order they are asked")
            if mesh.providers.isEmpty {
                SecondaryText("No device is paired yet.").accessibilityIdentifier("mesh.providers.empty")
            }
            ForEach(Array(mesh.providers.enumerated()), id: \.element.id) { index, p in
                ProviderCard(index: index, count: mesh.providers.count, p: p)
            }
        }
    }
}

private struct ProviderCard: View {
    @ObservedObject private var mesh = MeshController.shared
    let index: Int
    let count: Int
    let p: ProviderRowModel
    @State private var endpointText = ""
    @State private var endpointNote = ""
    @State private var confirmRevoke = false

    private var borrowBinding: Binding<Bool> {
        Binding(get: { p.routeEnabled }, set: { mesh.setBorrow(p.id, enabled: $0) })
    }

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space2) {
            HStack(spacing: HyleSeam.space2) {
                Text("\(index + 1).").font(HyleSeam.font(.body)).foregroundStyle(HyleSeam.textSecondary)
                ProvenanceBadge(kind: .peer)
                Text(p.name).font(HyleSeam.font(.body)).foregroundStyle(HyleSeam.textPrimary)
                    .accessibilityIdentifier("mesh.p\(index).name")
            }
            HStack(spacing: HyleSeam.space2) {
                Image(systemName: p.state.symbolName).foregroundStyle(HyleSeam.textPrimary).accessibilityHidden(true)
                Text(p.state.word).font(HyleSeam.font(.label)).foregroundStyle(HyleSeam.textPrimary)
                    .accessibilityIdentifier("mesh.p\(index).state")
                Text("alias \(p.alias)").font(HyleSeam.font(.small)).foregroundStyle(HyleSeam.textSecondary)
                    .accessibilityIdentifier("mesh.p\(index).alias")
            }
            if p.state != .revoked {
                HStack(spacing: HyleSeam.space3) {
                    Button("Move up") { mesh.moveUp(p.id) }.disabled(index == 0).accessibilityIdentifier("mesh.p\(index).up")
                    Button("Move down") { mesh.moveDown(p.id) }.disabled(index >= count - 1).accessibilityIdentifier("mesh.p\(index).down")
                    Button("Revoke") { confirmRevoke = true }.accessibilityIdentifier("mesh.p\(index).revoke")
                }
                Toggle("Borrow from this device", isOn: borrowBinding)
                    .font(HyleSeam.font(.body))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .accessibilityIdentifier("mesh.p\(index).borrow")
                SecondaryText(MeshCopy.borrowBox)
                SecondaryText(MeshCopy.statusBox)
                SecondaryText("Addresses: \(p.endpoints.isEmpty ? "none known" : p.endpoints.joined(separator: ", "))")
                    .accessibilityIdentifier("mesh.p\(index).endpoints")
                HStack(spacing: HyleSeam.space2) {
                    TextField("host:port on your network", text: $endpointText)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled(true)
                        .keyboardType(.numbersAndPunctuation)
                        .font(HyleSeam.font(.body))
                        .foregroundStyle(HyleSeam.textPrimary)
                        .padding(HyleSeam.space2)
                        .overlay(RoundedRectangle(cornerRadius: HyleSeam.radius).stroke(HyleSeam.hairlineStrong, lineWidth: 1))
                        .accessibilityIdentifier("mesh.p\(index).endpoint.field")
                    Button("Add address") { endpointNote = mesh.addEndpoint(p.id, hostPort: endpointText); endpointText = "" }
                        .accessibilityIdentifier("mesh.p\(index).endpoint.add")
                }
                if !endpointNote.isEmpty { SecondaryText(endpointNote).accessibilityIdentifier("mesh.p\(index).endpoint.note") }
            } else {
                SecondaryText("Revoked. This device is never asked again. Forget it to pair it again.")
                Button("Forget") { mesh.forget(p.id) }.accessibilityIdentifier("mesh.p\(index).forget")
            }
        }
        .padding(HyleSeam.space3)
        .overlay(RoundedRectangle(cornerRadius: HyleSeam.radius).stroke(HyleSeam.hairline, lineWidth: 1))
        .alert("Revoke \(p.name)?", isPresented: $confirmRevoke) {
            Button("Revoke", role: .destructive) { mesh.revoke(p.id) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("This device will never be asked again, and it can no longer ask this one. To pair it again you must forget it first.")
        }
    }
}

private struct MeshNotes: View {
    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space2) {
            BodyText("Capability list")
            SecondaryText(MeshCopy.manifestBox).accessibilityIdentifier("mesh.manifest")
            SecondaryText(MeshCopy.watchNote)
            SecondaryText(MeshCopy.localNetworkNote)
        }
    }
}

// MARK: Try

/// The "Use my devices" panel under the local Try: the same prompt, sent to the first device of the list that answers, with where it ran and why.
struct MeshTryPanel: View {
    @ObservedObject private var mesh = MeshController.shared
    @State private var prompt = ""
    @State private var model = "stories15m"
    @State private var stream = true

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space3) {
            BodyText("Use my devices")
            if !mesh.meshOn {
                SecondaryText("Use my devices is off. Turn it on under Devices to send a prompt to a paired device.")
                    .accessibilityIdentifier("mesh.try.off")
            } else {
                SecondaryText("The prompt goes to the first paired device in your list that is ready, and only when you press the button.")
                TextField("Prompt", text: $prompt)
                    .font(HyleSeam.font(.body))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .padding(HyleSeam.space2)
                    .overlay(RoundedRectangle(cornerRadius: HyleSeam.radius).stroke(HyleSeam.hairlineStrong, lineWidth: 1))
                    .accessibilityIdentifier("mesh.try.prompt")
                TextField("Model id the device lends", text: $model)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled(true)
                    .font(HyleSeam.font(.body))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .padding(HyleSeam.space2)
                    .overlay(RoundedRectangle(cornerRadius: HyleSeam.radius).stroke(HyleSeam.hairlineStrong, lineWidth: 1))
                    .accessibilityIdentifier("mesh.try.model")
                Toggle("Stream the answer", isOn: $stream)
                    .font(HyleSeam.font(.body))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .accessibilityIdentifier("mesh.try.stream")
                HStack(spacing: HyleSeam.space3) {
                    Button("Generate on my devices") { mesh.tryMesh(prompt: prompt, model: model, stream: stream) }
                        .disabled(mesh.tryRunning)
                        .accessibilityIdentifier("mesh.try.run")
                    if mesh.tryRunning {
                        Button("Stop") { mesh.stopTry() }.accessibilityIdentifier("mesh.try.stop")
                    }
                }
                if mesh.tryRunning { BodyText("\u{25C6} Working ...").accessibilityIdentifier("mesh.try.running") }
                SecondaryText("Runs finished: \(mesh.tryRuns)").accessibilityIdentifier("mesh.try.runs")
                if let e = mesh.tryError { BodyText("\u{25B2} \(e)").accessibilityIdentifier("mesh.try.error") }
                if !mesh.tryText.isEmpty {
                    Text(mesh.tryText)
                        .font(HyleSeam.font(.body))
                        .foregroundStyle(HyleSeam.textPrimary)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityIdentifier("mesh.try.output")
                }
                if let o = mesh.tryOutcome {
                    ProvenanceBadge(kind: .peer)
                    SecondaryText("Served by \(o.servedBy)").accessibilityIdentifier("mesh.try.servedby")
                    SecondaryText("Egress: \(o.egress). Attempts: \(o.attemptIds.count).").accessibilityIdentifier("mesh.try.egress")
                    if let f = o.failoverLine { BodyText("\u{25C6} \(f)").accessibilityIdentifier("mesh.try.failover") }
                    if !o.droppedFields.isEmpty {
                        SecondaryText("Not sent to the device: \(o.droppedFields.joined(separator: ", ")).")
                    }
                }
            }
        }
        .onAppear { mesh.refresh() }
    }
}

// MARK: Ledger and Status

struct MeshLedgerSection: View {
    @ObservedObject private var mesh = MeshController.shared

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space2) {
            BodyText("Mesh ledger")
            SecondaryText("Every connection and message to another device is one row, written before it is sent. The attempt id is the same on the other device's ledger.")
            SecondaryText("\(mesh.ledgerRows.count) mesh rows").accessibilityIdentifier("mesh.ledger.count")
            ForEach(Array(mesh.ledgerRows.prefix(200).enumerated()), id: \.offset) { entry in
                Text(LedgerLine.text(entry.element))
                    .font(HyleSeam.font(.small))
                    .foregroundStyle(HyleSeam.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("mesh.ledger.row.\(entry.offset)")
            }
        }
        .onAppear { mesh.refresh() }
    }
}

struct MeshStatusLine: View {
    @ObservedObject private var mesh = MeshController.shared

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space2) {
            BodyText(mesh.meshOn ? "Use my devices: on (requester only)" : "Use my devices: off")
                .accessibilityIdentifier("status.mesh")
            SecondaryText("This device only borrows. It never lends, never listens for connections and holds no key for another device. \(mesh.providers.count) paired.")
        }
        .onAppear { mesh.refresh() }
    }
}
