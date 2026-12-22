// The one owner of the requester on iPhone and iPad (s3-apple-app): the master switch, the MeshClient, pairing, the ordered provider list, Try over the mesh and the
// mesh ledger. REQUESTER ONLY: no listener, no lending, no discovery, no key held for anyone else. Foreground only: the client is told whether the app is active
// and refuses to dial when it is not. There is no timer in this file that dials, and nothing here runs at launch (the identity key is created when the person
// turns "Use my devices" on, never before).
//
// Evidence level: COMPILED BY CI ONLY (macos-26). Nothing in this file has been type-checked where it was written (no Xcode).
import AsomMeshClient
import AsomMeshCore
import AsomMeshTransport
import Foundation
import SwiftUI
import UIKit

/// A thread-safe flag the client reads from its own queues.
final class AtomicFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var v: Bool
    init(_ v: Bool) { self.v = v }
    var value: Bool {
        get { lock.lock(); defer { lock.unlock() }; return v }
        set { lock.lock(); v = newValue; lock.unlock() }
    }
}

@MainActor
final class MeshController: ObservableObject {
    static let shared = MeshController()

    /// `self-ui:ios` is the caller package of every request this app makes for itself (A10, CD-19).
    static let callerPkg = "self-ui:ios"
    static let appPairingId = "xyz.mdhv.asom.mobile"

    enum PairStage: Equatable {
        case idle
        case preview(name: String, endpoints: [String])
        case dialing(name: String)
        case sas(code: String, name: String, approved: Bool)
        case done(name: String)
        case failed(String)
    }

    @Published private(set) var meshOn: Bool
    @Published private(set) var consented: Bool
    @Published private(set) var providers: [ProviderRowModel] = []
    @Published var linkText = ""
    @Published private(set) var stage: PairStage = .idle
    @Published private(set) var message: String?
    @Published private(set) var tryRunning = false
    @Published private(set) var tryText = ""
    @Published private(set) var tryOutcome: TryOutcome?
    /// How many tries have ended (served or failed) since launch. The UI shows it, so a UI test can tell a finished run from the previous one.
    @Published private(set) var tryRuns = 0
    @Published private(set) var tryError: String?
    @Published private(set) var ledgerRows: [RouteRow] = []
    @Published private(set) var keyTier = "not created"

    private static let onKey = "asomMeshOn"
    private static let consentKey = "asomMeshConsented"
    private static let orderKey = "asomMeshProviderOrder"

    private let foreground: AtomicFlag
    private let meshSwitch: AtomicFlag
    private var client: MeshClient?
    private var ticket: PairingTicket?
    private var tryTask: Task<Void, Never>?
    private let directory: String

    private init() {
        let d = UserDefaults.standard
        consented = d.bool(forKey: Self.consentKey)
        meshOn = d.bool(forKey: Self.onKey) && d.bool(forKey: Self.consentKey)
        foreground = AtomicFlag(UIApplication.shared.applicationState == .active)
        meshSwitch = AtomicFlag(d.bool(forKey: Self.onKey) && d.bool(forKey: Self.consentKey))
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?.path ?? NSTemporaryDirectory()
        directory = support + "/asom-mesh"
        let nc = NotificationCenter.default
        let fg = foreground
        nc.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: nil) { _ in fg.value = true }
        nc.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: nil) { _ in fg.value = false }
    }

    var ledgerPath: String { AppleMesh.Files(directory: directory).ledger }
    var hasClient: Bool { client != nil }

    // MARK: the master switch

    /// Called only from the consent dialog's "I understand, turn on". Until then nothing exists: no key, no directory, no file.
    func turnOn() {
        UserDefaults.standard.set(true, forKey: Self.consentKey)
        UserDefaults.standard.set(true, forKey: Self.onKey)
        consented = true
        meshOn = true
        meshSwitch.value = true
        _ = ensureClient()
        refresh()
    }

    /// Off: the client stops offering any provider (`meshEnabled` is false), so no request reaches a peer. Pairings stay; nothing is deleted.
    func turnOff() {
        UserDefaults.standard.set(false, forKey: Self.onKey)
        meshOn = false
        meshSwitch.value = false
        refresh()
    }

    /// The client is built lazily and only while the switch is on, so a launch with the switch off does nothing.
    private func ensureClient() -> MeshClient? {
        if let c = client { return c }
        guard meshOn else { return nil }
        do {
            let idiomPad = UIDevice.current.userInterfaceIdiom == .pad
            let flag = meshSwitch
            let fg = foreground
            let c = try AppleMesh.makeClient(directory: directory, deviceName: idiomPad ? "iPad" : "iPhone", platform: idiomPad ? .ipados : .ios,
                                             appPairingId: Self.appPairingId, foreground: { fg.value }, meshEnabled: { flag.value })
            try? FileManager.default.setAttributes([.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication], ofItemAtPath: directory)
            client = c
            applyStoredOrder(c)
            keyTier = "key held on this device only"
            return c
        } catch {
            // The reason is shown (an error code or case name; never key material) so a failed first run names its cause instead of only the symptom.
            message = "Could not start: the identity key or the ledger could not be opened, so nothing was created. Reason: \(String(describing: error))"
            return nil
        }
    }

    /// Reads state for a screen that just appeared. Does not create anything when the switch is off.
    func refresh() {
        if meshOn { _ = ensureClient() }
        providers = client.map { c in c.providers().map { ProviderRowModel.make($0, endpoints: c.endpointList($0.pin)) } } ?? []
        ledgerRows = FileManager.default.fileExists(atPath: ledgerPath) ? LedgerLine.readAll(path: ledgerPath) : []
    }

    // MARK: pairing (this device is S: it shows the six digits, the other device types them)

    /// Step one: look at the pasted or scanned text. Nothing is dialled; the person sees the name the other device claims and where it would be dialled.
    func inspect(_ text: String) {
        linkText = text
        switch PairingPreview.inspect(text, nowSec: Int64(Date().timeIntervalSince1970)) {
        case let .ready(name, endpoints): stage = .preview(name: name, endpoints: endpoints)
        case let .refused(why): stage = .failed(why)
        }
    }

    /// Step two: "Connect to <name>?" was answered yes. Dials (foreground only) and shows the six digits to read out on the other device.
    func connect() {
        guard case let .preview(name, _) = stage, let c = ensureClient() else { return }
        stage = .dialing(name: name)
        let link = linkText
        Task { [self] in
            do {
                let t = try await c.pair(uri: link)
                ticket = t
                stage = .sas(code: t.sas, name: t.peerName, approved: false)
                let r = await t.result()
                ticket = nil
                switch r {
                case .success:
                    linkText = ""
                    stage = .done(name: t.peerName)
                case let .failure(e):
                    linkText = ""
                    stage = .failed(MeshWording.error(e))
                }
                refresh()
            } catch {
                linkText = ""
                stage = .failed(MeshWording.error(error))
            }
        }
    }

    /// The other device accepted the code typed there and this device agrees: approve here. The pairing is committed only when both sides have approved.
    func approve() {
        guard case let .sas(code, name, _) = stage else { return }
        stage = .sas(code: code, name: name, approved: true)
        ticket?.approve()
    }

    func decline() {
        ticket?.decline()
        if case .sas = stage { linkText = ""; stage = .failed("You declined. Nothing was paired.") }
    }

    func dismissPairing() {
        if case .sas = stage { ticket?.decline() }
        stage = .idle
        linkText = ""
    }

    // MARK: the provider list

    func moveUp(_ id: String) { move(id, by: -1) }
    func moveDown(_ id: String) { move(id, by: 1) }

    private func move(_ id: String, by delta: Int) {
        guard let c = client, let i = providers.firstIndex(where: { $0.id == id }) else { return }
        let j = i + delta
        guard providers.indices.contains(j) else { return }
        c.reorder(from: i, to: j)
        saveOrder(c)
        refresh()
    }

    func setBorrow(_ id: String, enabled: Bool) {
        guard let c = client, let p = providers.first(where: { $0.id == id }) else { return }
        _ = c.setRouting(p.pin, enabled: enabled)
        refresh()
    }

    func revoke(_ id: String) {
        guard let c = client, let p = providers.first(where: { $0.id == id }) else { return }
        _ = c.revoke(p.pin)
        refresh()
    }

    func forget(_ id: String) {
        guard let c = client, let p = providers.first(where: { $0.id == id }) else { return }
        _ = c.forget(p.pin)
        saveOrder(c)
        refresh()
    }

    /// A manual endpoint goes through the same destination test as the QR's. Returns the sentence to show.
    func addEndpoint(_ id: String, hostPort: String) -> String {
        guard let c = client, let p = providers.first(where: { $0.id == id }) else { return "No such device." }
        let ok = c.addEndpoint(p.pin, hostPort: hostPort)
        refresh()
        return ok ? "Address saved." : "That address was refused. Only addresses on your own network are allowed (no public address, no name)."
    }

    private func saveOrder(_ c: MeshClient) {
        UserDefaults.standard.set(c.providers().map { $0.pin.nodeId }, forKey: Self.orderKey)
    }

    private func applyStoredOrder(_ c: MeshClient) {
        guard let stored = UserDefaults.standard.stringArray(forKey: Self.orderKey) else { return }
        for (target, id) in stored.enumerated() {
            let now = c.providers().map { $0.pin.nodeId }
            if let from = now.firstIndex(of: id), target < now.count { c.reorder(from: from, to: target) }
        }
    }

    // MARK: Try over the mesh

    func tryMesh(prompt: String, model: String, stream: Bool) {
        guard !tryRunning else { return }
        tryText = ""
        tryOutcome = nil
        tryError = nil
        guard meshOn, let c = ensureClient() else { tryError = MeshWording.error(MeshClientError.meshDisabled); return }
        guard let id = TryBody.validModelId(model) else { tryError = "That is not a model id."; return }
        tryRunning = true
        let body = TryBody.make(model: id, prompt: prompt.isEmpty ? "Once upon a time" : prompt, stream: stream, maxTokens: 24)
        let request = ChatRequest(callerPkg: Self.callerPkg, requestId: UUID().uuidString.lowercased().replacingOccurrences(of: "-", with: ""), model: id, body: body, stream: stream,
                                  maxTokens: 24, deadlineMs: 90_000)
        tryTask = Task { [self] in
            var acc = AnswerAccumulator(streamed: stream)
            do {
                for try await event in c.chat(request) {
                    switch event {
                    case .head: break
                    case let .chunk(bytes):
                        acc.feed(bytes)
                        tryText = acc.text
                    case let .done(result):
                        acc.finish()
                        tryText = acc.text
                        tryOutcome = TryOutcome(text: acc.text, servedBy: result.servedBy, egress: result.egress, failoverLine: MeshWording.failover(result.failover),
                                                attemptIds: result.attemptIds, droppedFields: result.droppedFields)
                    }
                }
            } catch {
                acc.finish()
                tryText = acc.text
                tryError = MeshWording.error(error)
            }
            tryRunning = false
            tryRuns += 1
            refresh()
        }
    }

    func stopTry() { tryTask?.cancel() }
}
