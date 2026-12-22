// The pure logic behind the iPhone and iPad requester screens (s3-apple-app). No SwiftUI, no UIKit, no Network: it imports only the portable AsomMesh
// products, so the same file is type-checked on Linux by apple/App/ci/typecheck_mesh_model.sh. The views and the controller (MeshController.swift) hold
// no logic that is not here.
//
// REQUESTER ONLY. iOS never lends, never listens, never browses and holds no key for anyone else (OD-2, OD-S3-3, OD-S3-12).
// Re-exported on purpose: AsomMobileTests links NO AsomMesh product of its own and gets these two modules through `@testable import AsomMobile`. Two Xcode targets that
// both depend on the same Swift package product make Xcode build that product (and every third-party product beneath it) as a dynamic PackageProduct framework, and
// on Xcode 26.6 that graph failed to link on the simulator (CI run 48992318468: X509's framework link input Crypto_..._PackageProduct.framework was never produced). With
// the app as the only consumer the packages link statically, which the generic-device build of the same graph already does.
@_exported import AsomMeshClient
@_exported import AsomMeshCore
import Foundation

enum MeshCopy {
    /// The owner-facing Amendment 3 text, in the iPhone and iPad form (the Android form is `AMENDMENT_3_COPY` in app/ui/DevicesScreen.kt). Shown before the
    /// switch can be turned on; nothing is created (no key, no file, no connection) until "I understand".
    static let amendment3 =
        "Use my devices lets this iPhone or iPad borrow the models of your other devices that you pair, and only those.\n\n" +
        "This device is a requester only: it never lends its own model to anyone, never listens for connections and never holds a key for another device. " +
        "Nothing about this device (power, heat, whether it is free, what it can run) is sent to a paired device.\n\n" +
        "What is never sent this way: keys, which apps you use, or ledger rows. A prompt goes to another device only when you press Generate here, to a device you " +
        "paired on BOTH sides and left switched on in the list below.\n\n" +
        "This device starts no connection to another device unless you are looking at this app and you asked for one (pairing, or a prompt you sent). " +
        "Every connection and message is written to your ledger first. Nothing is uploaded anywhere."

    static let borrowBox =
        "Borrow: the prompts you send from the Try screen may go to this device, in the order of this list. A prompt is never split between devices, " +
        "and once an answer has started it is never moved to another device."

    static let statusBox =
        "Status: this iPhone or iPad sends no status to this device and asks for none. What this device says about itself (its name) is its own word and is " +
        "always shown as self-reported."

    static let manifestBox =
        "Capability list (manifest): not requested. This build never asks a paired device for its capability list, so there is nothing to approve and nothing to show."

    static let watchNote =
        "The Apple Watch is not part of the mesh. It keeps its own behaviour and no relay runs through this phone (OD-S3-12)."

    static let localNetworkNote =
        "The first connection to a device on your own network may show the system's Local Network question. Allow it for pairing and borrowing to work."
}

/// A one-line, glyph-and-word state for the provider list. Red and green carry nothing (the owner is colourblind): the meaning is the glyph and the word.
enum ProviderState: Equatable {
    case paired, cooling, off, suspended, revoked

    init(_ p: ProviderInfo) {
        switch p.status {
        case .some(.revoked): self = .revoked
        case .some(.suspended): self = .suspended
        case .some(.paired):
            if !p.routeEnabled { self = .off } else if p.coolingDown { self = .cooling } else { self = .paired }
        case .none: self = .revoked
        }
    }

    var word: String {
        switch self {
        case .paired: return "ready"
        case .cooling: return "cooling down"
        case .off: return "borrow off"
        case .suspended: return "paused"
        case .revoked: return "revoked"
        }
    }

    /// Distinct shapes: circle, diamond, square, triangle, cross.
    var symbolName: String {
        switch self {
        case .paired: return "circle.fill"
        case .cooling: return "diamond.fill"
        case .off: return "square"
        case .suspended: return "triangle.fill"
        case .revoked: return "xmark.square.fill"
        }
    }
}

struct ProviderRowModel: Identifiable, Equatable {
    let id: String
    let pin: Pin
    let name: String
    let alias: String
    let state: ProviderState
    let routeEnabled: Bool
    let endpoints: [String]
    var tag: String { pin.nodeTag }

    static func make(_ p: ProviderInfo, endpoints: [(endpoint: String, source: String)]) -> ProviderRowModel {
        ProviderRowModel(id: p.pin.nodeId, pin: p.pin, name: p.name, alias: p.alias, state: ProviderState(p), routeEnabled: p.routeEnabled,
                         endpoints: endpoints.map { "\($0.endpoint) (\($0.source))" })
    }
}

/// What the person sees between pasting a link and tapping Connect: the name the other device says it has, and where it will be dialled. Nothing is dialled yet.
enum PairingPreview: Equatable {
    case ready(name: String, endpoints: [String])
    case refused(String)

    static func inspect(_ raw: String, nowSec: Int64) -> PairingPreview {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return .refused("Paste or scan a pairing link first.") }
        switch QrUri.parse(text, nowSec: nowSec) {
        case let .ok(p): return .ready(name: PeerText.displayName(p.name), endpoints: p.endpoints.map { $0.description })
        case let .reject(code, _): return .refused(MeshWording.qrReject(code))
        }
    }
}

enum MeshWording {
    static func qrReject(_ code: QrReject) -> String {
        switch code {
        case .scheme: return "That is not an asom pairing link."
        case .version: return "That pairing link is from a version this app does not understand."
        case .expired, .badExpiry, .expiryTooFar: return "That pairing link has expired. Show a new one on the other device."
        case .addressNotEligible, .dnsName: return "That link points at an address this app will not connect to. Only addresses on your own network are allowed."
        case .tooLong: return "That text is too long to be a pairing link."
        default: return "That is not a valid pairing link (\(code.rawValue))."
        }
    }

    static func abort(_ r: AbortReason) -> String {
        switch r {
        case .declinedLocal: return "You declined. Nothing was paired."
        case .declinedRemote: return "The other device declined. Nothing was paired."
        case .triesExhausted: return "The code typed on the other device did not match. Nothing was paired."
        case .transcriptMismatch: return "The two devices did not agree on the connection. Nothing was paired."
        case .timeout, .windowExpired: return "The pairing window ran out. Nothing was paired."
        case .connectionLost: return "The connection was lost. Nothing was paired."
        case .peerExists: return "This device is already paired."
        case .revokedPeer: return "This device was revoked here. Forget it first to pair it again."
        default: return "Pairing stopped (\(r.rawValue)). Nothing was paired."
        }
    }

    static func error(_ e: Error) -> String {
        guard let m = e as? MeshClientError else { return "The request failed." }
        return error(m)
    }

    /// The typed form: no dynamic cast, so a caller (and a test hosted in another binary) never depends on type identity across modules.
    static func error(_ m: MeshClientError) -> String {
        switch m {
        case .notForeground: return "Open this app in the foreground to use your devices."
        case let .qr(c): return qrReject(c)
        case .noEndpoint: return "No address is known for that device. Add one under the device."
        case let .dialFailed(code): return "Could not connect (\(code))."
        case .ledgerUnavailable: return "The ledger could not be written, so nothing was sent."
        case .notPaired: return "That device is not paired."
        case .noProvider: return "No provider: no paired device is switched on for borrowing."
        case let .providersFailed(code): return "Every provider failed (\(code))."
        case .streamInterrupted: return "The answer was interrupted. It is not sent to another device."
        case .cancelled: return "Cancelled."
        case let .pairingFailed(r): return abort(r)
        case .meshDisabled: return "Use my devices is off."
        }
    }

    static func failover(_ f: String?) -> String? {
        switch f {
        case "peer-unavailable": return "Failover: the earlier device declined or was not reachable, so the next device in your list answered."
        case "peer-lost": return "Failover: the earlier device had the prompt and was lost or too slow, so the next device in your list answered."
        case let .some(other): return "Failover: \(other)"
        case .none: return nil
        }
    }
}

/// Turns the bytes of a borrowed answer into text: an SSE stream of chat.completion.chunk events, or one chat.completion object. Foundation JSON only, and a
/// malformed piece is skipped, never shown raw.
struct AnswerAccumulator {
    private(set) var text = ""
    private var pending = ""
    private var whole = Data()
    private let streamed: Bool

    init(streamed: Bool) { self.streamed = streamed }

    mutating func feed(_ bytes: [UInt8]) {
        if !streamed { whole.append(contentsOf: bytes); return }
        pending += String(decoding: bytes, as: UTF8.self)
        while let nl = pending.firstIndex(of: "\n") {
            let line = String(pending[pending.startIndex..<nl]).trimmingCharacters(in: .whitespaces)
            pending = String(pending[pending.index(after: nl)...])
            consume(line)
        }
    }

    mutating func finish() {
        if streamed {
            if !pending.isEmpty { consume(pending.trimmingCharacters(in: .whitespacesAndNewlines)); pending = "" }
        } else if let obj = try? JSONSerialization.jsonObject(with: whole) as? [String: Any],
                  let choices = obj["choices"] as? [[String: Any]], let msg = choices.first?["message"] as? [String: Any], let c = msg["content"] as? String {
            text = c
        }
    }

    private mutating func consume(_ line: String) {
        guard line.hasPrefix("data:") else { return }
        let payload = line.dropFirst(5).trimmingCharacters(in: .whitespaces)
        if payload == "[DONE]" || payload.isEmpty { return }
        guard let d = payload.data(using: .utf8), let obj = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else { return }
        if let err = obj["error"] as? [String: Any], err["code"] as? String == "MESH_STREAM_INTERRUPTED" { return }
        guard let choices = obj["choices"] as? [[String: Any]], let first = choices.first else { return }
        if let delta = first["delta"] as? [String: Any], let c = delta["content"] as? String { text += c }
        else if let c = first["text"] as? String { text += c }
    }
}

/// The result of one Try over the mesh, ready to show: where it ran, who answered, and why the first device did not.
struct TryOutcome: Equatable {
    let text: String
    let servedBy: String
    let egress: String
    let failoverLine: String?
    let attemptIds: [String]
    let droppedFields: [String]
}

enum TryBody {
    /// The OpenAI-shaped body for one user prompt. The model id is the requester's own offer; the peer can never change it (T15).
    static func make(model: String, prompt: String, stream: Bool, maxTokens: Int) -> [UInt8] {
        let obj: [String: Any] = ["model": model, "stream": stream, "max_tokens": maxTokens, "messages": [["role": "user", "content": prompt]]]
        let data = (try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys])) ?? Data("{}".utf8)
        return Array(data)
    }

    /// A model id the lender protocol accepts, or nil. The rule is the wire layer's own (`Rules.isModelId`).
    static func validModelId(_ s: String) -> String? {
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
        return Rules.isModelId(t) ? t : nil
    }
}

/// A row of the mesh ledger, as a line of words for the Ledger screen. The attempt id is shown in full: it is the join key with the lender's own ledger.
enum LedgerLine {
    static func text(_ r: RouteRow) -> String {
        var parts: [String] = []
        parts.append(r.meshKind?.rawValue ?? (r.terminal == true ? "request" : "row"))
        if let p = r.phase { parts.append(p.rawValue) }
        parts.append("status \(r.status)")
        if let c = r.meshCode { parts.append(c) }
        if let a = r.peerAlias ?? r.peerNode { parts.append("peer \(a)") }
        if let d = r.destAddr { parts.append("to \(d) via \(r.addrSource ?? "?")") }
        if let m = r.servedModel ?? Optional(r.requestedModel).flatMap({ $0.isEmpty ? nil : $0 }) { parts.append(m) }
        if let b = r.bytesIn { parts.append("in \(b) B") }
        if r.bytesOut > 0 { parts.append("out \(r.bytesOut) B") }
        if let id = r.attemptId { parts.append("attempt \(id)") }
        return parts.joined(separator: ", ")
    }

    /// Newest first.
    static func readAll(path: String) -> [RouteRow] {
        guard let r = try? JsonlSink.read(path: path) else { return [] }
        return Array(r.rows.reversed())
    }
}
