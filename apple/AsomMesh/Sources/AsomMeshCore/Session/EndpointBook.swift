// Where to dial each paired peer: endpoints from the QR, from the peer's own authenticated HELLO_ACK, from the user, and the last one that worked.
// EVERY source goes through the same destination test (trust 6.6 / R41-T-06) before it is stored and again before a DIAL row; a HELLO announcement with
// nothing eligible changes nothing. Persisted next to the registry, owner-only, replaced atomically.
import Foundation

public struct KnownEndpoint: Sendable, Equatable {
    public let endpoint: QrEndpoint
    public let source: EndpointSource
    public let overlay: Bool
}

public final class EndpointBook: @unchecked Sendable {
    private let lock = NSLock()
    private var byPin: [String: [KnownEndpoint]] = [:]
    private let path: String?
    private let policy: AddressPolicy

    /// `path` nil keeps the book in memory (tests). `policy` is the production policy unless a test target passes its own.
    public init(path: String? = nil, policy: AddressPolicy = .mesh) {
        self.path = path
        self.policy = policy
        if let p = path, let data = FileManager.default.contents(atPath: p), case let .success(doc) = StrictJSON.parse([UInt8](data)), let rows = doc.member("peers")?.members {
            for m in rows {
                guard let arr = m.value.elements else { continue }
                byPin[m.name] = arr.compactMap { e in
                    guard let a = e.member("addr")?.stringValue, let port = e.member("port")?.intValue, let s = e.member("source")?.stringValue, let src = EndpointSource(rawValue: s),
                          case let .bool(ov)? = e.member("overlay"), let ep = Endpoints.parse(a.contains(":") ? "[\(a)]:\(port)" : "\(a):\(port)") else { return nil }
                    return KnownEndpoint(endpoint: ep, source: src, overlay: ov)
                }
            }
        }
    }

    private static let rank: [EndpointSource: Int] = [.user: 0, .qr: 1, .hello: 2, .lastKnown: 3]

    /// Stores an endpoint if it passes the destination test for its source. Returns whether it was stored.
    @discardableResult
    public func add(_ pin: Pin, endpoint: QrEndpoint, source: EndpointSource, overlay: Bool = false) -> Bool {
        guard DestinationEligibility.check(addr: endpoint.addr, port: endpoint.port, source: source, overlaySelected: overlay, policy: policy) == .eligible else { return false }
        lock.withLock {
            var list = byPin[pin.nodeId] ?? []
            list.removeAll { $0.endpoint == endpoint }
            list.append(KnownEndpoint(endpoint: endpoint, source: source, overlay: overlay))
            list.sort { (EndpointBook.rank[$0.source] ?? 9) < (EndpointBook.rank[$1.source] ?? 9) }
            byPin[pin.nodeId] = list
        }
        persist()
        return true
    }

    /// The endpoints a peer announced in its authenticated HELLO_ACK: replaces the learned `hello` and `lastKnown` ones, only with what is eligible
    /// (`qr` and `user` stay). An announcement with nothing eligible changes nothing.
    public func learn(_ pin: Pin, announced: [Endpoint]) {
        let eligible = HelloEndpoints.eligibleOnly(announced, policy: policy)
        guard !eligible.isEmpty else { return }
        lock.withLock {
            var list = (byPin[pin.nodeId] ?? []).filter { $0.source == .qr || $0.source == .user }
            for e in eligible {
                guard let q = Endpoints.parse(e.addr.contains(":") ? "[\(e.addr)]:\(e.port)" : "\(e.addr):\(e.port)") else { continue }
                if !list.contains(where: { $0.endpoint == q }) { list.append(KnownEndpoint(endpoint: q, source: .hello, overlay: e.via == .overlay)) }
            }
            list.sort { (EndpointBook.rank[$0.source] ?? 9) < (EndpointBook.rank[$1.source] ?? 9) }
            byPin[pin.nodeId] = list
        }
        persist()
    }

    /// The endpoint that just worked becomes the preferred last-known one unless the user or the QR already named it.
    public func noteWorked(_ pin: Pin, _ endpoint: QrEndpoint) {
        lock.withLock {
            var list = byPin[pin.nodeId] ?? []
            if let i = list.firstIndex(where: { $0.endpoint == endpoint }) {
                if list[i].source == .hello { list[i] = KnownEndpoint(endpoint: endpoint, source: .lastKnown, overlay: list[i].overlay) }
                let item = list.remove(at: i)
                list.insert(item, at: 0)
            }
            byPin[pin.nodeId] = list
        }
        persist()
    }

    public func endpoints(_ pin: Pin) -> [KnownEndpoint] { lock.withLock { byPin[pin.nodeId] ?? [] } }
    public func forget(_ pin: Pin) {
        lock.withLock { byPin[pin.nodeId] = nil }
        persist()
    }

    private func persist() {
        guard let path else { return }
        let snapshot: [(String, [KnownEndpoint])] = lock.withLock { byPin.map { ($0.key, $0.value) }.sorted { $0.0 < $1.0 } }
        let peers: [JMember] = snapshot.map { key, list in
            JMember(name: key, value: .array(list.map { k in
                .object([JMember(name: "addr", value: .string(k.endpoint.addr)), JMember(name: "port", value: .int(Int64(k.endpoint.port))),
                         JMember(name: "source", value: .string(k.source.rawValue)), JMember(name: "overlay", value: .bool(k.overlay))])
            }))
        }
        guard let bytes = try? JCS.serialize(.object([JMember(name: "format", value: .string("asom-endpoints/1")), JMember(name: "peers", value: .object(peers))])) else { return }
        _ = AtomicFile.write(path: path, bytes: bytes)
    }
}

/// Write a file the way the registry does: a temp file next to it (0600), fsync, rename, fsync the directory.
public enum AtomicFile {
    public static func write(path: String, bytes: [UInt8]) -> Bool {
        var st = stat()
        if lstat(path, &st) == 0, (st.st_mode & S_IFMT) != S_IFREG { return false }
        let tmp = path + ".tmp.\(getpid())"
        let fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { return false }
        var off = 0
        var ok = true
        while off < bytes.count {
            let n = bytes.withUnsafeBytes { sysWrite(fd, $0.baseAddress! + off, bytes.count - off) }
            if n <= 0 { ok = false; break }
            off += n
        }
        if ok { ok = JsonlSink.defaultForce(fd) }
        close(fd)
        if !ok { unlink(tmp); return false }
        if rename(tmp, path) != 0 { unlink(tmp); return false }
        let dir = (path as NSString).deletingLastPathComponent
        let dfd = open(dir.isEmpty ? "." : dir, O_RDONLY)
        if dfd >= 0 { _ = fsync(dfd); close(dfd) }
        return true
    }
}
