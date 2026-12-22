// The public requester API of the Apple mesh lane, for s3-apple-app: pair(uri:), the SAS, approve(), providers, reorder(), revoke(), chat(request, stream).
// REQUESTER ONLY. It never listens, never lends, never browses and has no locKey: a peer is reached only at an endpoint the owner scanned or typed, or one the peer
// itself announced inside an authenticated session. It dials only while the app is in the foreground and only for a reason (a pairing the person started, or a
// request the app made); there is no timer in this file that dials.
//
// The transport is a port (`PeerDialer`): Network.framework on a device (AsomMeshTransport), an in-memory pipe in the Linux tests.
import AsomMeshCore
import Foundation

public struct DialedConnection: Sendable {
    public let connection: PeerConnection
    /// The pin of the node key in the chain the peer presented, as the verify block extracted it.
    public let presentedPin: Pin
    public let peerPath: PeerPath
    public init(connection: PeerConnection, presentedPin: Pin, peerPath: PeerPath) {
        self.connection = connection; self.presentedPin = presentedPin; self.peerPath = peerPath
    }
}

public struct DialFailure: Error, Sendable, Equatable {
    /// One of the closed DIAL outcome codes: refused, timeout, pin-mismatch, not-tls, local-network-denied, firewall-blocked.
    public let code: String
    /// Diagnostic text only (the NWError / OSStatus behind the code). Never a ledger value, never part of equality, never contains key material.
    public let detail: String
    public init(_ code: String, detail: String = "") { self.code = code; self.detail = detail }
    public static func == (a: DialFailure, b: DialFailure) -> Bool { a.code == b.code }
}

/// What the transport needs from the client: the verify block calls `verifyChain` and nothing else decides trust.
public protocol PeerDialer: Sendable {
    /// Blocks until the TLS handshake is done or failed (the dial budget: LAN 1.5 s, overlay 3 s, enforced by the dialer). `expect` is what the verify block
    /// hands the chain to. `onReceive` and `onClose` stay registered for the connection's life.
    func dial(endpoint: QrEndpoint, expect: ChainMode, policy: AddressPolicy, overlay: Bool, onReceive: @escaping @Sendable ([UInt8]) -> Void, onClose: @escaping @Sendable () -> Void) throws -> DialedConnection
}

public enum MeshClientError: Error, Equatable {
    case notForeground
    case qr(QrReject)
    case noEndpoint
    case dialFailed(String)
    case ledgerUnavailable
    case notPaired
    case noProvider
    case providersFailed(lastCode: String)
    /// The stream broke after the app had received bytes: reported in-band as MESH_STREAM_INTERRUPTED, never spliced onto another peer.
    case streamInterrupted
    case cancelled
    case pairingFailed(AbortReason)
    case meshDisabled
}

public struct ProviderInfo: Sendable, Equatable {
    public let pin: Pin
    public let name: String
    public let status: PeerStatus?
    public let routeEnabled: Bool
    public let alias: String
    public let coolingDown: Bool
}

public struct ChatRequest: Sendable {
    public let callerPkg: String
    public let requestId: String
    public let model: String
    /// The OpenAI-shaped request body as the app made it; the T16 normaliser is applied before it leaves.
    public let body: [UInt8]
    public let stream: Bool
    public let maxTokens: Int64
    public let deadlineMs: Int64
    public init(callerPkg: String, requestId: String, model: String, body: [UInt8], stream: Bool, maxTokens: Int64 = 1024, deadlineMs: Int64 = 60_000) {
        self.callerPkg = callerPkg; self.requestId = requestId; self.model = model; self.body = body; self.stream = stream; self.maxTokens = maxTokens; self.deadlineMs = deadlineMs
    }
}

public struct ChatResult: Sendable, Equatable {
    /// `X-Asom-Egress`: the furthest class that received this request's content. Always `peer` here (this lane never reaches cloud or local).
    public let egress: String
    /// `X-Asom-Served-By`: `peer:<alias>/<offered model>`. The model is always the id this requester offered (T15).
    public let servedBy: String
    /// `X-Asom-Failover`: set when an earlier provider declined or was lost.
    public let failover: String?
    public let droppedFields: [String]
    public let attemptIds: [String]
}

public enum ChatEvent: Sendable, Equatable {
    case head(status: Int)
    case chunk([UInt8])
    case done(ChatResult)
}

public struct PairingTicket: Sendable {
    /// The six digits to read out on the OTHER device. This device never types and the other device shows no code of its own.
    public let sas: String
    public let peerName: String
    public let approve: @Sendable () -> Void
    public let decline: @Sendable () -> Void
    public let result: @Sendable () async -> Result<Pin, MeshClientError>
}

public final class MeshClient: @unchecked Sendable {
    public struct Config: Sendable {
        public let identity: RequesterIdentity
        /// The pairing id of the calling app (a stable string); with `localAliasKey` it names a peer to that app without revealing the peer's pin.
        public let appPairingId: String
        public let localAliasKey: [UInt8]
        public let sessionDeadlineMs: Int64
        public init(identity: RequesterIdentity, appPairingId: String, localAliasKey: [UInt8], sessionDeadlineMs: Int64 = 60_000) {
            self.identity = identity; self.appPairingId = appPairingId; self.localAliasKey = localAliasKey; self.sessionDeadlineMs = sessionDeadlineMs
        }
    }

    private let config: Config
    private let registry: PeerRegistry
    private let endpoints: EndpointBook
    private let node: NodeLedger
    private let dialer: PeerDialer
    private let foreground: @Sendable () -> Bool
    private let meshEnabled: @Sendable () -> Bool
    private let clock: @Sendable () -> Int64
    private let random: @Sendable (Int) -> [UInt8]
    private let policy: AddressPolicy
    private let q = DispatchQueue(label: "asom.mesh.client")
    private let work = DispatchQueue(label: "asom.mesh.client.dial", qos: .userInitiated, attributes: .concurrent)
    private var order: ProviderOrder
    private var sessions: [String: RequesterSession] = [:]
    private var names: [String: String] = [:]

    /// `policy` is `.mesh` in production; only a test target (through `@testable import AsomMeshCore`) can build another one.
    public init(config: Config, registry: PeerRegistry, endpoints: EndpointBook, node: NodeLedger, dialer: PeerDialer, order: ProviderOrder = ProviderOrder(),
                foreground: @escaping @Sendable () -> Bool, meshEnabled: @escaping @Sendable () -> Bool = { true }, clock: @escaping @Sendable () -> Int64,
                random: @escaping @Sendable (Int) -> [UInt8], policy: AddressPolicy = .mesh) {
        self.config = config; self.registry = registry; self.endpoints = endpoints; self.node = node; self.dialer = dialer; self.order = order
        self.foreground = foreground; self.meshEnabled = meshEnabled; self.clock = clock; self.random = random; self.policy = policy
    }

    private func sessionId() -> String { Base64Strict.encodeURL(random(16)) }

    /// base32(trunc80(HMAC(localAliasKey, appPairingId || pin))): a stable name for a peer that does not reveal its pin to the app.
    public func alias(of pin: Pin) -> String {
        let mac = Hashes.hmacSHA256(key: config.localAliasKey, message: Array(config.appPairingId.utf8) + pin.bytes())
        return Pin.nodeTag(of: Array(mac.prefix(10)))
    }

    // MARK: pairing (S)

    /// Scans a QR payload (or a pasted one), dials D at an endpoint it names and runs the ceremony up to the code. Fails before any dial row when the app is in the
    /// background, and before any connection when the payload is not a valid asom pairing URI with only private LAN or overlay addresses.
    public func pair(uri: String) async throws -> PairingTicket {
        guard foreground() else { throw MeshClientError.notForeground }
        let payload: QrPayload
        switch QrUri.parse(uri, nowSec: clock() / 1000, policy: policy) {
        case let .ok(p): payload = p
        case let .reject(code, _): throw MeshClientError.qr(code)
        }
        return try await withCheckedThrowingContinuation { (cont: CheckedContinuation<PairingTicket, Error>) in
            work.async { self.runPairing(payload, cont) }
        }
    }

    private final class PairingBox: @unchecked Sendable {
        let lock = NSLock()
        var session: PairingSession?
        var pending: [[UInt8]] = []
        var handler: (@Sendable (PairingUiEvent) -> Void)?
        var resultCont: CheckedContinuation<Result<Pin, MeshClientError>, Never>?
        var result: Result<Pin, MeshClientError>?
        var sasSent = false
        var lostBeforeSession = false

        func emit(_ ev: PairingUiEvent) {
            lock.lock()
            let h = handler
            lock.unlock()
            h?(ev)
        }

        func deliver(_ bytes: [UInt8]) {
            lock.lock()
            let s = session
            if s == nil { pending.append(bytes) }
            lock.unlock()
            s?.receive(bytes)
        }

        /// A close that arrives before the session exists is kept (and replayed by `takeEarlyLoss`), never dropped: a ceremony on a connection that is already gone must end at once.
        func lost() {
            lock.lock()
            let s = session
            if s == nil { lostBeforeSession = true }
            lock.unlock()
            s?.connectionLost()
        }

        func takeEarlyLoss() -> Bool {
            lock.lock()
            defer { lock.unlock() }
            let l = lostBeforeSession
            lostBeforeSession = false
            return l
        }

        func set(_ r: Result<Pin, MeshClientError>) {
            lock.lock()
            if result != nil { lock.unlock(); return }
            result = r
            let c = resultCont
            resultCont = nil
            lock.unlock()
            c?.resume(returning: r)
        }

        func wait() async -> Result<Pin, MeshClientError> {
            await withCheckedContinuation { c in
                lock.lock()
                if let r = result { lock.unlock(); c.resume(returning: r) } else { resultCont = c; lock.unlock() }
            }
        }
    }

    private func runPairing(_ payload: QrPayload, _ cont: CheckedContinuation<PairingTicket, Error>) {
        var lastFailure = "refused"
        for ep in payload.endpoints {
            // destination eligibility for the QR source, then the DIAL intent row, then the connect (FC-1: no intent row, no SYN)
            guard DestinationEligibility.check(addr: ep.addr, port: ep.port, source: .qr, policy: policy) == .eligible else { lastFailure = "refused"; continue }
            guard foreground() else { return cont.resume(throwing: MeshClientError.notForeground) }
            let sid = sessionId()
            let box = PairingBox()
            var dialed: DialedConnection?
            let outcome: DialOutcome
            do {
                outcome = try node.dial(sessionId: sid, peerNode: payload.pinD.nodeTag, destAddr: ep.description, addrSource: "qr") {
                    do {
                        let d = try dialer.dial(endpoint: ep, expect: .expectPairing(payload.pinD), policy: policy, overlay: false,
                                                onReceive: { box.deliver($0) }, onClose: { box.lost() })
                        dialed = d
                        return DialResult(code: "connected", meter: nil, peerPath: d.peerPath, connection: { d.connection.close() })
                    } catch let f as DialFailure {
                        lastFailure = f.code
                        return DialResult(code: f.code)
                    } catch {
                        lastFailure = "refused"
                        return DialResult(code: "refused")
                    }
                }
            } catch { return cont.resume(throwing: MeshClientError.ledgerUnavailable) }
            guard outcome.code == "connected", let d = dialed else { continue }
            let session = PairingSession(payload: payload, ownPin: config.identity.pinValue, ownName: config.identity.name, platform: config.identity.platform, keyTier: config.identity.keyTier,
                                         registry: registry, node: node, sessionId: sid, peerPath: d.peerPath, connection: d.connection, handshakeOverhead: outcome.handshakeOverhead ?? 0,
                                         clock: clock, onEvent: { box.emit($0) })
            let resumedOnce = ResumeOnce()
            box.handler = { [weak self, weak session] ev in
                guard let self else { return }
                switch ev {
                case let .sas(code):
                    guard resumedOnce.take(), let s = session else { return }
                    let ticket = PairingTicket(sas: code, peerName: PeerText.displayName(payload.name), approve: { self.q.async { s.approve() } }, decline: { self.q.async { s.decline() } },
                                               result: { await box.wait() })
                    cont.resume(returning: ticket)
                case let .paired(pin):
                    // the person approved the pairing on this device, which includes routing to it: the provider list gets it now
                    self.q.async {
                        _ = self.registry.setRoute(pin, enabled: true, ceiling: .d1)
                        self.order.add(pin)
                        self.names[pin.nodeId] = payload.name
                    }
                    box.set(.success(pin))
                case let .failed(reason):
                    if resumedOnce.take() { cont.resume(throwing: MeshClientError.pairingFailed(reason)) }
                    box.set(.failure(.pairingFailed(reason)))
                }
            }
            box.lock.lock()
            box.session = session
            let early = box.pending
            box.pending = []
            box.lock.unlock()
            endpoints.add(payload.pinD, endpoint: ep, source: .qr)
            q.async {
                self.names[payload.pinD.nodeId] = payload.name
                session.start(presentedPin: d.presentedPin, freshNonceS: self.random(32))
                for b in early { session.receive(b) }
                if box.takeEarlyLoss() { session.connectionLost() }
            }
            return
        }
        cont.resume(throwing: MeshClientError.dialFailed(lastFailure))
    }

    private final class ResumeOnce: @unchecked Sendable {
        private let lock = NSLock()
        private var done = false
        func take() -> Bool {
            lock.lock()
            defer { lock.unlock() }
            if done { return false }
            done = true
            return true
        }
    }

    // MARK: providers

    public func providers() -> [ProviderInfo] {
        q.sync {
            let now = clock()
            return order.pins.map { pin in
                let lookup = registry.statusLookup(pin)
                var status: PeerStatus?
                if case let .known(s) = lookup { status = s }
                var routing = false
                if case .allow = registry.authorizeOutbound(pin) { routing = true }
                return ProviderInfo(pin: pin, name: PeerText.displayName(names[pin.nodeId] ?? registry.row(pin)?.label ?? "peer"), status: status, routeEnabled: routing,
                                    alias: alias(of: pin), coolingDown: order.isCoolingDown(pin, nowMs: now))
            }
        }
    }

    /// Adds peers the registry already knows (after a restart) to the provider list, in the registry's order, without changing an order the owner already set.
    public func loadProviders() {
        q.sync { for pin in registry.pins() { order.add(pin) } }
    }

    public func reorder(from: Int, to: Int) { q.sync { order.reorder(from: from, to: to) } }

    /// The owner revokes a peer: the row goes first, then the open session is closed (the registry's own decision, re-read: GOAWAY revoked), and the peer's
    /// endpoints are forgotten. A revoked pin can never be re-paired until it is forgotten.
    @discardableResult
    public func revoke(_ pin: Pin) -> RegistryResult {
        q.sync {
            let r = registry.revoke(pin, nowMs: clock())
            sessions[pin.nodeId]?.close()
            sessions[pin.nodeId] = nil
            endpoints.forget(pin)
            return r
        }
    }

    @discardableResult
    public func pause(_ pin: Pin) -> RegistryResult {
        q.sync {
            let r = registry.pause(pin, nowMs: clock())
            sessions[pin.nodeId]?.close()
            sessions[pin.nodeId] = nil
            return r
        }
    }

    @discardableResult
    public func restore(_ pin: Pin) -> RegistryResult { q.sync { registry.restore(pin, nowMs: clock()) } }

    /// Forgets a REVOKED peer entirely (the only way to pair it again).
    @discardableResult
    public func forget(_ pin: Pin) -> RegistryResult {
        q.sync {
            let r = registry.forget(pin)
            order.remove(pin)
            names[pin.nodeId] = nil
            endpoints.forget(pin)
            return r
        }
    }

    // MARK: owner controls added for s3-apple-app (a manual endpoint, the borrow switch, a read of the endpoint list)

    /// The owner types an address for a peer. It goes through the same destination test as every other source (source `user`: RFC 1918, link-local, `fc00::/7`,
    /// `fe80::/10`; never public, wildcard, DNS or a literal that is not an address) and is stored only when it passes. Returns whether it was stored.
    @discardableResult
    public func addEndpoint(_ pin: Pin, hostPort: String) -> Bool {
        guard let ep = Endpoints.parse(hostPort.trimmingCharacters(in: .whitespaces)) else { return false }
        return endpoints.add(pin, endpoint: ep, source: .user)
    }

    /// The endpoints known for a peer, as `host:port` text with the source that named them (`qr`, `hello`, `user`, `lastKnown`).
    public func endpointList(_ pin: Pin) -> [(endpoint: String, source: String)] {
        endpoints.endpoints(pin).map { ($0.endpoint.description, $0.source.rawValue) }
    }

    /// The borrow switch of one peer: whether this device may send that peer its own requests. Turning it off closes an open session to it.
    @discardableResult
    public func setRouting(_ pin: Pin, enabled: Bool) -> RegistryResult {
        q.sync {
            let r = registry.setRoute(pin, enabled: enabled, ceiling: .d1)
            if !enabled { sessions[pin.nodeId]?.close(); sessions[pin.nodeId] = nil }
            return r
        }
    }

    // MARK: chat

    public func chat(_ request: ChatRequest) -> AsyncThrowingStream<ChatEvent, Error> {
        AsyncThrowingStream { cont in
            let job = ChatJob(client: self, request: request, cont: cont)
            cont.onTermination = { _ in job.cancel() }
            self.q.async { job.next() }
        }
    }

    fileprivate func candidates(for body: [UInt8], model: String) -> [Pin] {
        guard meshEnabled() else { return [] }
        return order.candidates(nowMs: clock(), registry: registry) { _ in
            if case .peerNotACandidate = PeerBodyNormaliser.normalise(body: body, offeredModel: model, peerSupports: []) { return false }
            if case .malformed = PeerBodyNormaliser.normalise(body: body, offeredModel: model, peerSupports: []) { return false }
            return true
        }
    }

    /// One request's walk down the owner's list. All of its state is touched on the client's serial queue.
    fileprivate final class ChatJob: AttemptListener, @unchecked Sendable {
        let client: MeshClient
        let request: ChatRequest
        let cont: AsyncThrowingStream<ChatEvent, Error>.Continuation
        var run: FailoverRun
        var currentPin: Pin?
        var currentAttempt: String?
        var attemptIds: [String] = []
        var delivered = false
        var finished = false
        var failover: FailoverValue?
        var lastCode = "PEER_UNAVAILABLE"
        var dropped: [String] = []
        var attemptIndex = 0
        var headStatus = 200

        init(client: MeshClient, request: ChatRequest, cont: AsyncThrowingStream<ChatEvent, Error>.Continuation) {
            self.client = client; self.request = request; self.cont = cont
            run = FailoverRun(candidates: client.candidates(for: request.body, model: request.model))
        }

        func cancel() {
            client.q.async {
                if self.finished { return }
                self.finished = true
                if let pin = self.currentPin, let id = self.currentAttempt { self.client.sessions[pin.nodeId]?.cancel(attemptId: id, reason: .clientGone) }
            }
        }

        func fail(_ e: MeshClientError) {
            if finished { return }
            finished = true
            cont.finish(throwing: e)
        }

        func next() {
            if finished { return }
            guard client.foreground() else { return fail(.notForeground) }
            guard let pin = run.begin() else { return fail(attemptIds.isEmpty ? .noProvider : .providersFailed(lastCode: lastCode)) }
            currentPin = pin
            client.work.async { self.connectAndOffer(pin) }
        }

        private func connectAndOffer(_ pin: Pin) {
            do {
                let session = try client.ensureSession(pin)
                client.q.async { self.offer(session, pin) }
            } catch let e as MeshClientError {
                client.q.async { self.attemptEnded(.lost(contentSent: false), code: "PEER_UNREACHABLE", fatal: e == .ledgerUnavailable ? e : nil) }
            } catch {
                client.q.async { self.attemptEnded(.lost(contentSent: false), code: "PEER_UNREACHABLE", fatal: nil) }
            }
        }

        private func offer(_ session: RequesterSession, _ pin: Pin) {
            if finished { return }
            guard case let .ok(body, droppedNames) = PeerBodyNormaliser.normalise(body: request.body, offeredModel: request.model, peerSupports: []) else {
                return attemptEnded(.protocolError, code: "PROTOCOL_ERROR", fatal: nil)
            }
            dropped = droppedNames
            let spec = OfferSpec(callerPkg: request.callerPkg, requestId: request.requestId, attemptIndex: attemptIndex, model: request.model, deadlineMs: request.deadlineMs,
                                 estTokensIn: Int64(body.count / 4), maxTokens: request.maxTokens, stream: request.stream)
            attemptIndex += 1
            do {
                let id = try session.offer(spec, body: body, listener: self)
                currentAttempt = id
                attemptIds.append(id)
            } catch is LedgerUnavailable {
                // FC-1: the intent row is not durable, nothing was sent, and NO further candidate is tried
                fail(.ledgerUnavailable)
            } catch {
                attemptEnded(.lost(contentSent: false), code: "PEER_UNREACHABLE", fatal: nil)
            }
        }

        // AttemptListener (called on the client's queue: the session is only ever driven from there)
        func onAccepted(_ accept: InferAccept) -> Bool { !finished }
        func onHead(_ head: InferHead) { headStatus = head.status; if !finished { cont.yield(.head(status: head.status)) } }
        func onChunk(_ bytes: [UInt8]) {
            if finished { return }
            if !bytes.isEmpty { delivered = true }
            cont.yield(.chunk(bytes))
        }

        func onFinished(_ o: AttemptOutcome) {
            if finished { return }
            lastCode = o.meshCode ?? lastCode
            let end: AttemptEnd
            if o.status == 200 && o.terminal == .done { end = .served }
            else if let d = o.decline { end = .declined(retryAfterMs: d.retryAfterMs) }
            else if o.firstTokenLate { end = .firstTokenLate }
            else if o.terminal == .cancelled && finished { end = .cancelledByApp }
            else if o.error == .protocolError || o.meshCode == "PROTOCOL_ERROR" { end = .protocolError }
            else { end = .lost(contentSent: o.contentSent) }
            attemptEnded(end, code: o.meshCode ?? "PEER_UNAVAILABLE", fatal: nil)
        }

        private func attemptEnded(_ end: AttemptEnd, code: String, fatal: MeshClientError?) {
            if finished { return }
            lastCode = code
            if let f = fatal { return fail(f) }
            var order = client.order
            let step = run.end(end, deliveredBytesToApp: delivered, order: &order, nowMs: client.clock())
            client.order = order
            switch step {
            case .stop(.served):
                finished = true
                let pin = currentPin!
                let value = failover
                cont.yield(.done(ChatResult(egress: "peer", servedBy: "peer:\(client.alias(of: pin))/\(request.model)", failover: value?.rawValue, droppedFields: dropped, attemptIds: attemptIds)))
                cont.finish()
            case .stop(.bytesAlreadyDelivered): fail(.streamInterrupted)
            case .stop(.cancelled): fail(.cancelled)
            case .stop: fail(.providersFailed(lastCode: lastCode))
            case let .tryNext(_, f):
                failover = f
                currentAttempt = nil
                next()
            }
        }
    }

    /// An established session to `pin`, dialled if there is none. Runs on the dial queue (it blocks until the handshake is done), never on the state queue.
    fileprivate func ensureSession(_ pin: Pin) throws -> RequesterSession {
        if let s = q.sync(execute: { sessions[pin.nodeId] }), !s.closed, s.phase == .established { return s }
        guard case .allow = registry.authorizeOutbound(pin) else { throw MeshClientError.notPaired }
        guard foreground() else { throw MeshClientError.notForeground }
        let known = endpoints.endpoints(pin)
        guard !known.isEmpty else { throw MeshClientError.noEndpoint }
        var lastFailure = "refused"
        for k in known {
            // destination eligibility for THIS endpoint's source, then authorizeOutbound, then the durable DIAL intent row, then the connect
            guard DestinationEligibility.check(addr: k.endpoint.addr, port: k.endpoint.port, source: k.source, overlaySelected: k.overlay, policy: policy) == .eligible else { continue }
            let sid = sessionId()
            let holder = SessionHolder()
            var dialed: DialedConnection?
            let outcome: DialOutcome
            do {
                outcome = try node.dial(sessionId: sid, peerNode: pin.nodeTag, destAddr: k.endpoint.description, addrSource: k.source.rawValue) {
                    do {
                        let d = try dialer.dial(endpoint: k.endpoint, expect: .expectPaired(pin), policy: policy, overlay: k.overlay,
                                                onReceive: { bytes in holder.receive(bytes, on: self.q) }, onClose: { holder.lost(on: self.q) })
                        dialed = d
                        return DialResult(code: "connected", meter: nil, peerPath: d.peerPath, connection: { d.connection.close() })
                    } catch let f as DialFailure {
                        lastFailure = f.code
                        return DialResult(code: f.code)
                    } catch {
                        lastFailure = "refused"
                        return DialResult(code: "refused")
                    }
                }
            } catch { throw MeshClientError.ledgerUnavailable }
            guard outcome.code == "connected", let d = dialed else { continue }
            let session = RequesterSession(identity: config.identity, peer: pin, peerNodeTag: pin.nodeTag, peerPath: d.peerPath, sessionId: sid, node: node, connection: d.connection,
                                           handshakeOverhead: outcome.handshakeOverhead ?? 0, clock: clock, ids: { Base64Strict.encodeURL(self.random(16)) })
            let ready = DispatchSemaphore(value: 0)
            q.async {
                holder.attach(session)
                do { try session.start() } catch { session.close() }
                ready.signal()
            }
            ready.wait()
            // wait (bounded by the HELLO budget) for the HELLO_ACK
            let deadline = Date().addingTimeInterval(Double(SessionTimers.helloWaitMs) / 1000.0 + 0.5)
            while Date() < deadline {
                let p = q.sync { () -> SessionPhase in session.tick(); return session.phase }
                if p == .established { endpoints.noteWorked(pin, k.endpoint); remember(pin, session); return session }
                if p == .closed { break }
                Thread.sleep(forTimeInterval: 0.01)
            }
            q.sync { session.close() }
            lastFailure = "timeout"
        }
        throw MeshClientError.dialFailed(lastFailure)
    }

    fileprivate final class SessionHolder: @unchecked Sendable {
        private let lock = NSLock()
        private var session: RequesterSession?
        private var early: [[UInt8]] = []
        func attach(_ s: RequesterSession) {
            lock.lock()
            session = s
            let e = early
            early = []
            lock.unlock()
            for b in e { s.receive(b) }
        }
        func receive(_ bytes: [UInt8], on q: DispatchQueue) {
            lock.lock()
            guard let s = session else { early.append(bytes); lock.unlock(); return }
            lock.unlock()
            q.async { s.receive(bytes) }
        }
        func lost(on q: DispatchQueue) {
            lock.lock()
            let s = session
            lock.unlock()
            q.async { s?.connectionLost() }
        }
    }

    /// The owner-visible record of the sessions this client holds open (closed ones are dropped).
    public func openSessionCount() -> Int { q.sync { sessions.values.filter { !$0.closed }.count } }

    /// A housekeeping tick for the app to call while it is in the foreground (timers of open sessions only; it never dials).
    public func tick() { q.sync { for s in sessions.values { s.tick() } } }

    /// Stores a session once it is established (called by `ensureSession`'s callers through the job).
    fileprivate func remember(_ pin: Pin, _ s: RequesterSession) { q.sync { sessions[pin.nodeId] = s } }
}

extension RequesterIdentity {
    /// The pin of this device's node key, as carried in `nodeId`.
    var pinValue: Pin { Pin.fromNodeId(nodeId)! }
}
