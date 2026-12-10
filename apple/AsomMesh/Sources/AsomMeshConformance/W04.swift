// W04: pairing. Kinds run here: qrParse, qrEncode, proofSas, proofVerify, commit, message, fsm with machine S under the R3 profile.
// NOT implemented, each listed in ci/not-implemented.txt with its reason: fsm machine D (this lane never displays a QR), fsm profile r0 (the
// first-built machines, never selected by a host), registry (the registry vectors are run by the PeerRegistry tests when built; see APPLE_MESH.md).
import AsomMeshCore
import Foundation

public struct W04: Family {
    public let loopback: AddressPolicy?
    public init(loopback: AddressPolicy? = nil) { self.loopback = loopback }
    public let name = "W04"
    public let files = ["wire/W04-pairing.json"]

    public func observe(_ v: Vector) throws -> Observed {
        switch v.kind {
        case "qrParse": return try qrParse(v.input)
        case "qrEncode": return try qrEncode(v.input)
        case "proofSas": return try proofSas(v.input)
        case "proofVerify": return try proofVerify(v.input)
        case "commit": return try commit(v.input)
        case "message": return try message(v.input)
        case "fsm": return try fsm(v.input)
        case "registry": return try Registry.evaluate(v.input)
        default: throw LawViolation("unknown W04 kind \(v.kind)")
        }
    }

    private func policy(_ i: JValue) throws -> AddressPolicy {
        switch try i.str("policy") {
        case "mesh": return .mesh
        case "loopbackForTests":
            guard let lb = loopback else { throw NotImplemented("the loopback-permitting policy exists only behind @testable import (test target)") }
            return lb
        default: throw LawViolation("unknown address policy")
        }
    }

    private func expiry(_ i: JValue) throws -> QrExpiry {
        switch i.strOrNil("expiry") {
        case nil, "none": return .none
        case "enforce": return .enforce
        default: throw LawViolation("unknown expiry reading")
        }
    }

    private func payloadValue(_ p: QrPayload) -> JValue {
        jo([("k", js(p.pinD.nodeId)), ("a", jstrings(p.endpoints.map(\.description))), ("s", js(Base64Strict.encodeURL(p.secret))), ("x", jl(p.expirySec)), ("n", js(p.name))])
    }

    private func qrParse(_ i: JValue) throws -> Observed {
        let now = try i.int("nowSec")
        let pol = try policy(i), exp = try expiry(i)
        let text = try i.str("uri")
        switch QrUri.parse(text, nowSec: now, policy: pol, expiry: exp) {
        case let .ok(p):
            guard case let .ok(again) = QrUri.parse(QrUri.encode(p), nowSec: now, policy: pol, expiry: exp), payloadValue(again) == payloadValue(p) else {
                throw LawViolation("encode(parse(uri)) does not parse back to the same payload")
            }
            return .ok(payloadValue(p))
        case let .reject(code, _): return .reject(code.rawValue)
        }
    }

    private func qrEncode(_ i: JValue) throws -> Observed {
        guard let pin = Pin.fromNodeId(try i.str("k")), let secret = Base64Strict.decodeURLNoPad(try i.str("s")) else { throw LawViolation("bad qrEncode input") }
        let eps = try i.strings("a").map { s -> QrEndpoint in
            guard let e = Endpoints.parse(s) else { throw LawViolation("endpoint \(s)") }
            return e
        }
        let payload = QrPayload(pinD: pin, endpoints: eps, secret: secret, expirySec: try i.int("x"), name: try i.str("n"))
        let text = QrUri.encode(payload)
        guard case let .ok(back) = QrUri.parse(text, nowSec: try i.int("nowSec"), policy: .mesh), payloadValue(back) == payloadValue(payload) else {
            throw LawViolation("the encoded URI does not parse back to its payload")
        }
        return .ok(jo([("uri", js(text))]))
    }

    private func pin(_ i: JValue, _ k: String) throws -> Pin {
        guard let p = Pin.fromNodeId(try i.str(k)) else { throw LawViolation("\(k) is not a nodeId") }
        return p
    }

    private func b64(_ i: JValue, _ k: String, _ len: Int) throws -> [UInt8] {
        guard let b = Base64Strict.decodeURLNoPad(try i.str(k)), b.count == len else { throw LawViolation("\(k) is not \(len) bytes of base64url") }
        return b
    }

    private func proofSas(_ i: JValue) throws -> Observed {
        let pinD = try pin(i, "pinD"), pinS = try pin(i, "pinS")
        let secret = try b64(i, "secret", 32), nS = try b64(i, "nonceS", 32), nD = try b64(i, "nonceD", 32)
        let proof = PairCrypto.proof(secret: secret, pinD: pinD, pinS: pinS, nonceS: nS)
        let sas = PairCrypto.sas(pinD: pinD, pinS: pinS, nonceS: nS, nonceD: nD)
        guard PairCrypto.proofValid(secret: secret, pinD: pinD, pinS: pinS, nonceS: nS, presented: proof) else { throw LawViolation("a proof does not verify against itself") }
        return .ok(jo([("proof", js(Base64Strict.encodeURL(proof))), ("sas", js(sas)), ("transcriptHex", js(Hashes.hex(PairCrypto.transcript(pinD: pinD, pinS: pinS, nonceS: nS, nonceD: nD))))]))
    }

    private func proofVerify(_ i: JValue) throws -> Observed {
        let pinD = try pin(i, "pinD"), pinS = try pin(i, "pinS")
        let secret = try b64(i, "secret", 32), nS = try b64(i, "nonceS", 32)
        _ = try b64(i, "nonceD", 32)
        let text = try i.str("presented")
        let presented = text.utf8.count == 43 ? (Base64Strict.decodeURLNoPad(text) ?? []) : []
        if PairCrypto.proofValid(secret: secret, pinD: pinD, pinS: pinS, nonceS: nS, presented: presented) { return .ok(jo([("valid", .bool(true))])) }
        return .reject("PAIRING_PROOF_INVALID")
    }

    private func commit(_ i: JValue) throws -> Observed {
        let nonce = try b64(i, "nonceS", 32)
        let c = PairCrypto.commitNonce(nonce)
        let onWire = i.member("commitment") != nil ? try b64(i, "commitment", 32) : c
        let revealed = Base64Strict.decodeURLNoPad(try i.str("revealed")) ?? []
        return .ok(jo([("commitment", js(Base64Strict.encodeURL(c))), ("opens", .bool(PairCrypto.commitmentOpens(commitment: onWire, revealed: revealed)))]))
    }

    private func message(_ i: JValue) throws -> Observed {
        let payload = Array(try i.str("payload").utf8)
        func norm<T>(_ r: MsgParse<T>, _ enc: (T) -> [UInt8]) -> Observed {
            switch r {
            case let .reject(code, _): return .reject(code)
            case let .ok(v): return .ok(jo([("normal", js(String(decoding: enc(v), as: UTF8.self)))]))
            }
        }
        switch try i.str("type") {
        case "PAIR_HELLO": return norm(PairMessages.parseHello(payload), PairMessages.encodeHello)
        case "PAIR_CHALLENGE": return norm(PairMessages.parseChallenge(payload), PairMessages.encodeChallenge)
        case "PAIR_DECISION": return norm(PairMessages.parseDecision(payload), PairMessages.encodeDecision)
        case "PAIR_COMMIT": return norm(PairMessages.parseCommit(payload), PairMessages.encodeCommit)
        case "PAIR_COMMIT_ACK": return norm(PairMessages.parseCommitAck(payload), PairMessages.encodeCommitAck)
        default: throw LawViolation("unknown pairing message")
        }
    }

    // MARK: the S machine

    private func sEvent(_ o: JValue) throws -> SEvent {
        switch try o.str("e") {
        case "Scanned": return .scanned(QrUri.parse(try o.str("uri"), nowSec: try o.int("nowSec"), policy: try policy(o), expiry: try expiry(o)))
        case "UserConfirmConnect": return .userConfirmConnect(yes: try o.bool("yes"), nowMs: try o.int("nowMs"))
        case "DialResult":
            let presented = try o.strOrNil("presentedPin").map { s -> Pin in
                guard let p = Pin.fromNodeId(s) else { throw LawViolation("presentedPin") }
                return p
            }
            return .dialResult(presented: presented, freshNonceS: try o.hex("nonceSHex"), nowMs: try o.int("nowMs"))
        case "ChallengeReceived": return .challengeReceived(nonceD: try o.hex("nonceDHex"), nowMs: try o.int("nowMs"))
        case "ErrorReceived": return .errorReceived(code: try o.str("code"))
        case "LocalDecision": return .localDecision(approve: try o.bool("approve"))
        case "RemoteDecision": return .remoteDecision(approve: try o.bool("approve"))
        case "CommitReceived": return .commitReceived(transcript: try o.hex("transcriptHex"))
        case "RowDurable": return .rowDurable
        case "RowWriteFailed": return .rowWriteFailed
        case "Tick": return .tick(nowMs: try o.int("nowMs"))
        case "UserCancel": return .userCancel
        case "ConnectionLost": return .connectionLost
        case let e: throw LawViolation("unknown S event \(e)")
        }
    }

    private func fsm(_ i: JValue) throws -> Observed {
        let machine = try i.str("machine")
        if machine == "D" { throw NotImplemented("D machine: this lane never displays a QR and never opens a pairing window") }
        let profile = i.strOrNil("profile") ?? "r3"
        if profile == "r0" { throw NotImplemented("profile r0 (the machines as first built, SAS-grindable): never selected by a host, not ported") }
        guard profile == "r3" else { throw LawViolation("unknown pairing profile") }
        let cfg = PairFsmConfig(ownPin: try pin(i, "pinOwn"))
        let fsm = SFsm(cfg)
        var state = SState.idle
        var trace: [String] = []
        var localApproved = false
        for el in try i.arr("script") {
            let e = try sEvent(el)
            if case let .localDecision(approve) = e, approve { localApproved = true }
            let step = fsm.step(state, e)
            state = step.state
            trace.append(step.signature)
            if step.effects.contains(.writePairedRow) && !localApproved { throw LawViolation("L1: S requested a row write without the local approval") }
        }
        return .ok(jo([("trace", jstrings(trace))]))
    }
}
