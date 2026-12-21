// The Network.framework TLS 1.3 client. REQUESTER ONLY: this file creates NWConnection and nothing else; there is no listener type and no browser type in this
// module (CI greps for both). The peer is reached only at an endpoint the owner scanned or typed, or one the peer announced inside an authenticated session.
//
// Trust: the verify block hands the presented chain to `PeerChainVerifier` and to nothing else. SecTrust is never evaluated, the system roots are never consulted
// and a certificate the OS would call valid is not thereby trusted. TLS 1.3 only (min = max), no session resumption, no tickets, no false start, no 0-RTT (the
// client never sends early data), ALPN `asom-mesh/1` checked inside the verify block and again from the ready connection's metadata, and no SNI is sent because
// the peer is dialled by IP literal (RFC 6066 forbids a literal address as a server name); a server_name in the metadata is a refusal unless it is only the dialled literal
// echoed back by Network.framework (`ServerNamePolicy`; hosted run 156308391157 showed the framework reports it).
// Cellular is prohibited on the connection's parameters, and the peer path (lan or overlay) is read from the connected interface, never guessed.
//
// Evidence level: COMPILED BY CI ONLY (macos-26). Written on a Linux builder with no Network.framework; UNVERIFIED until a hosted run has been seen.
#if canImport(Network) && canImport(Security)
import AsomMeshClient
import AsomMeshCore
import Foundation
import Network
import Security

public final class NetworkPeerDialer: PeerDialer, @unchecked Sendable {
    public static let alpn = "asom-mesh/1"
    public static let lanBudgetSec = 1.5
    public static let overlayBudgetSec = 3.0

    private let leaf: @Sendable (Int64) throws -> (identity: SecIdentity, node: SecCertificate)
    private let registry: PeerRegistry
    private let clock: @Sendable () -> Int64
    private let queue = DispatchQueue(label: "asom.mesh.nw", qos: .userInitiated)
    private let diagLock = NSLock()
    private var diagSink: (@Sendable (String) -> Void)?

    /// TEST/CI evidence only: a local closure told why an ESTABLISHED connection ended (the Network.framework error behind a bare "connection lost": a receive error, an EOF, a send
    /// error, or a late state change). It never leaves the process, and production code never sets it.
    public var closeDiagnostics: (@Sendable (String) -> Void)? {
        get { diagLock.withLock { diagSink } }
        set { diagLock.withLock { diagSink = newValue } }
    }

    /// `leaf` supplies the local identity and node certificate (see `AppleLeaf.current`); `clock` is epoch milliseconds.
    public init(registry: PeerRegistry, leaf: @escaping @Sendable (Int64) throws -> (identity: SecIdentity, node: SecCertificate), clock: @escaping @Sendable () -> Int64) {
        self.registry = registry
        self.leaf = leaf
        self.clock = clock
    }

    private final class Verdicts: @unchecked Sendable {
        private let lock = NSLock()
        var pin: Pin?
        var rejection: ChainReject?
        var alpnOk = false
        var sawServerName = false
        var serverName = "nil"
        var verifyRan = false
        var chainLen = -1
        var lastError = ""
        func set(_ f: () -> Void) { lock.withLock(f) }
        func snapshot() -> (verifyRan: Bool, chainLen: Int, alpnOk: Bool, sawServerName: Bool, serverName: String, rejection: ChainReject?, pin: Pin?, lastError: String) {
            lock.withLock { (verifyRan, chainLen, alpnOk, sawServerName, serverName, rejection, pin, lastError) }
        }
    }

    private final class NWPeerConnection: PeerConnection, @unchecked Sendable {
        let connection: NWConnection
        private let lock = NSLock()
        private var closed = false
        var onClose: (@Sendable () -> Void)?
        var diag: (@Sendable (String) -> Void)?

        init(_ c: NWConnection) { connection = c }

        func write(_ bytes: [UInt8]) throws {
            if lock.withLock({ closed }) { throw DialFailure("refused") }
            connection.send(content: Data(bytes), completion: .contentProcessed { [weak self] error in
                if let error { self?.diag?("send completed with error: \(error)"); self?.close(); self?.onClose?() }
            })
        }

        func close() {
            let already = lock.withLock { () -> Bool in
                let a = closed
                closed = true
                return a
            }
            if !already { connection.cancel() }
        }
    }

    public func dial(endpoint: QrEndpoint, expect: ChainMode, policy: AddressPolicy, overlay: Bool, onReceive: @escaping @Sendable ([UInt8]) -> Void,
                     onClose: @escaping @Sendable () -> Void) throws -> DialedConnection {
        // Defence in depth: the client already tested this destination for its source before the DIAL row; the transport tests it again, with the policy it was handed.
        guard DestinationEligibility.check(addr: endpoint.addr, port: endpoint.port, source: .user, overlaySelected: overlay, policy: policy) == .eligible else { throw DialFailure("refused") }
        let local: (identity: SecIdentity, node: SecCertificate)
        do { local = try leaf(clock() / 1000) } catch { throw DialFailure("refused") }

        let verdicts = Verdicts()
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_set_max_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_add_tls_application_protocol(sec, NetworkPeerDialer.alpn)
        sec_protocol_options_set_tls_resumption_enabled(sec, false)
        sec_protocol_options_set_tls_tickets_enabled(sec, false)
        sec_protocol_options_set_tls_false_start_enabled(sec, false)
        if let id = sec_identity_create_with_certificates(local.identity, [local.node] as CFArray) { sec_protocol_options_set_local_identity(sec, id) }
        let registry = self.registry
        let clock = self.clock
        let dialedAddress = endpoint.addr
        sec_protocol_options_set_verify_block(sec, { metadata, _, complete in
            var chain: [[UInt8]] = []
            sec_protocol_metadata_access_peer_certificate_chain(metadata) { cert in
                let ref = sec_certificate_copy_ref(cert).takeRetainedValue()
                chain.append([UInt8](SecCertificateCopyData(ref) as Data))
            }
            var alpn: String?
            if let p = sec_protocol_metadata_get_negotiated_protocol(metadata) { alpn = String(cString: p) }
            let reportedName = sec_protocol_metadata_get_server_name(metadata).map { String(cString: $0) }
            let nameOk = ServerNamePolicy.acceptable(reported: reportedName, dialedAddress: dialedAddress)
            verdicts.set { verdicts.verifyRan = true; verdicts.chainLen = chain.count; verdicts.alpnOk = alpn == NetworkPeerDialer.alpn; verdicts.sawServerName = !nameOk; verdicts.serverName = reportedName ?? "nil" }
            guard alpn == NetworkPeerDialer.alpn, nameOk else { complete(false); return }
            // SecTrust is NOT consulted. The one trust path is verifyPeerChain.
            switch PeerChainVerifier.verify(chain: chain, mode: expect, nowEpochSec: clock() / 1000, registry: { registry.statusLookup($0) }, pairingWindowOpen: { false }) {
            case let .accepted(pin, _):
                verdicts.set { verdicts.pin = pin }
                complete(true)
            case let .rejected(code, _):
                verdicts.set { verdicts.rejection = code }
                complete(false)
            }
        }, DispatchQueue(label: "asom.mesh.nw.verify"))

        let tcp = NWProtocolTCP.Options()
        let budget = overlay ? NetworkPeerDialer.overlayBudgetSec : NetworkPeerDialer.lanBudgetSec
        tcp.connectionTimeout = Int(budget.rounded(.up))
        tcp.enableKeepalive = true
        let params = NWParameters(tls: tls, tcp: tcp)
        params.prohibitedInterfaceTypes = [.cellular]
        params.includePeerToPeer = false
        params.allowLocalEndpointReuse = false

        let host: NWEndpoint.Host
        if endpoint.ipv6, let a = IPv6Address(endpoint.addr) { host = .ipv6(a) } else if !endpoint.ipv6, let a = IPv4Address(endpoint.addr) { host = .ipv4(a) } else { throw DialFailure("refused") }
        guard let port = NWEndpoint.Port(rawValue: UInt16(endpoint.port)) else { throw DialFailure("refused") }
        let conn = NWConnection(host: host, port: port, using: params)
        let peer = NWPeerConnection(conn)
        peer.onClose = onClose
        let diag = self.closeDiagnostics
        peer.diag = diag
        let dialStart = Date()
        let late: @Sendable (String) -> Void = { text in diag?("\(text) (\(Int(Date().timeIntervalSince(dialStart) * 1000)) ms after dial start)") }

        let ready = DispatchSemaphore(value: 0)
        let outcome = OutcomeBox()
        conn.stateUpdateHandler = { state in
            switch state {
            case .ready: outcome.finish(.ready, ready)
            case let .failed(e): verdicts.set { verdicts.lastError = "failed: \(e)" }; late("state failed: \(e)"); outcome.finish(.failed(NetworkPeerDialer.map(e, verdicts)), ready); onClose()
            case let .waiting(e): verdicts.set { verdicts.lastError = "waiting: \(e)" }; late("state waiting: \(e)"); outcome.finish(.failed(NetworkPeerDialer.map(e, verdicts)), ready)
            case .cancelled: late("state cancelled"); outcome.finish(.failed("refused"), ready)
            default: break
            }
        }
        conn.start(queue: queue)
        if ready.wait(timeout: .now() + budget + 0.5) == .timedOut { conn.cancel(); throw DialFailure("timeout") }
        guard case .ready = outcome.value else {
            conn.cancel()
            if case let .failed(code) = outcome.value {
                let d = verdicts.snapshot()
                throw DialFailure(code, detail: "NWError \(d.lastError); verifyBlockRan=\(d.verifyRan) chainLen=\(d.chainLen) alpnOk=\(d.alpnOk) sawServerName=\(d.sawServerName) reportedServerName=\(d.serverName) rejection=\(String(describing: d.rejection)) pin=\(d.pin != nil)")
            }
            throw DialFailure("refused")
        }
        // The handshake is done. Re-read what was negotiated: TLS 1.3, our ALPN, no server name, and a pin that the verify block accepted.
        let pin = verdicts.pin
        guard let pin else { conn.cancel(); throw DialFailure("pin-mismatch") }
        if let md = conn.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata {
            let sm = md.securityProtocolMetadata
            let version = sec_protocol_metadata_get_negotiated_tls_protocol_version(sm)
            let negotiated = sec_protocol_metadata_get_negotiated_protocol(sm).map { String(cString: $0) }
            guard version == .TLSv13, negotiated == NetworkPeerDialer.alpn else { conn.cancel(); throw DialFailure("not-tls", detail: "post-handshake: version=\(version) alpn=\(negotiated ?? "nil")") }
        } else {
            conn.cancel()
            throw DialFailure("not-tls", detail: "post-handshake: no TLS metadata on the ready connection")
        }
        // peerPath comes from the connected interface, never from the address
        var path: PeerPath?
        if let p = conn.currentPath {
            if p.usesInterfaceType(.wifi) || p.usesInterfaceType(.wiredEthernet) { path = .lan } else if overlay && p.usesInterfaceType(.other) { path = .overlay }
            // A connection to 127.0.0.1 runs over lo0, which Network.framework reports as `.loopback`. That is a LAN path only for a policy that allows loopback, and the
            // only such policy is the @testable test factory (the destination was already refused above for any other policy), so production is unchanged.
            if path == nil && policy.allowsLoopback && p.usesInterfaceType(.loopback) { path = .lan }
            // A same-host private address (the runner's own en0 address, dialled by a simulator app) is routed over lo0 too. It is a LAN path only when the
            // destination passed DestinationEligibility and is assigned to one of this host's own non-loopback interfaces; 127/8 and ::1 stay refused.
            if path == nil && p.usesInterfaceType(.loopback)
                && SameHostRouting.loopbackPathIsLan(addr: endpoint.addr, port: endpoint.port, policy: policy, ownInterfaceAddresses: NetworkPeerDialer.ownInterfaceAddresses()) { path = .lan }
            if p.usesInterfaceType(.cellular) { path = nil }
        }
        guard let peerPath = path else { conn.cancel(); throw DialFailure("local-network-denied") }
        NetworkPeerDialer.receiveLoop(conn, onReceive, onClose, late)
        return DialedConnection(connection: peer, presentedPin: pin, peerPath: peerPath)
    }

    /// The addresses assigned to this host's own interfaces that are up and not loopback (getifaddrs), in the canonical text the endpoint parser produces.
    static func ownInterfaceAddresses() -> Set<String> {
        var out = Set<String>()
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return out }
        defer { freeifaddrs(head) }
        var cur: UnsafeMutablePointer<ifaddrs>? = first
        while let p = cur {
            defer { cur = p.pointee.ifa_next }
            let flags = Int32(p.pointee.ifa_flags)
            guard flags & IFF_UP != 0, flags & IFF_LOOPBACK == 0, let sa = p.pointee.ifa_addr else { continue }
            let family = Int32(sa.pointee.sa_family)
            guard family == AF_INET || family == AF_INET6 else { continue }
            var buf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let len = socklen_t(family == AF_INET ? MemoryLayout<sockaddr_in>.size : MemoryLayout<sockaddr_in6>.size)
            guard getnameinfo(sa, len, &buf, socklen_t(buf.count), nil, 0, NI_NUMERICHOST) == 0 else { continue }
            var text = String(cString: buf).lowercased()
            if let pct = text.firstIndex(of: "%") { text = String(text[text.startIndex..<pct]) }
            if family == AF_INET6 { if let e = Endpoints.parse("[\(text)]:1") { text = e.addr } else { continue } }
            out.insert(text)
        }
        return out
    }

    private final class OutcomeBox: @unchecked Sendable {
        enum Value { case pending, ready, failed(String) }
        private let lock = NSLock()
        private var v = Value.pending
        var value: Value { lock.withLock { v } }
        func finish(_ x: Value, _ sem: DispatchSemaphore) {
            let first = lock.withLock { () -> Bool in
                if case .pending = v { v = x; return true }
                return false
            }
            if first { sem.signal() }
        }
    }

    private static func receiveLoop(_ c: NWConnection, _ onReceive: @escaping @Sendable ([UInt8]) -> Void, _ onClose: @escaping @Sendable () -> Void, _ diag: @escaping @Sendable (String) -> Void) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { data, _, isComplete, error in
            if let d = data, !d.isEmpty { onReceive([UInt8](d)) }
            if error != nil || isComplete {
                diag("receive ended: error=\(error.map { "\($0)" } ?? "nil") isComplete=\(isComplete) bytes=\(data?.count ?? 0)")
                onClose()
                return
            }
            receiveLoop(c, onReceive, onClose, diag)
        }
    }

    /// Maps a Network.framework error onto the closed DIAL outcome codes.
    private static func map(_ e: NWError, _ v: Verdicts) -> String {
        if v.rejection != nil { return "pin-mismatch" }  // the chain the peer presented was refused by verifyPeerChain
        switch e {
        case let .posix(code):
            switch code {
            case .ECONNREFUSED: return "refused"
            case .ETIMEDOUT: return "timeout"
            case .EHOSTUNREACH, .ENETUNREACH, .ENETDOWN, .EPERM, .EACCES: return "local-network-denied"
            case .EPROTO: return "not-tls"
            default: return "refused"
            }
        case .tls: return "not-tls"
        case .dns: return "refused"
        @unknown default: return "refused"
        }
    }
}
#endif
