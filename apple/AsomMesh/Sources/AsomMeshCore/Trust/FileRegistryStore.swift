// The peer registry's file store: one JSON document, owner-only (0600), replaced atomically (write a temp file next to it, fsync, rename, fsync the directory).
// A symbolic link or a non-regular file at the path is refused. A file that is not exactly the document this store wrote is `unreadable` (the registry then denies:
// law L5), never "empty". On iOS the file belongs under the app's data-protection class (set by the host app; this type only guarantees the POSIX side).
import Foundation

public final class FileRegistryStore: PeerStore, @unchecked Sendable {
    public let path: String
    private let lock = NSLock()
    private var failWritesForTests = false

    public init(path: String) { self.path = path }

    private enum Loaded {
        case rows([StoredRow])
        case unreadable
    }

    private func load() -> Loaded {
        var st = stat()
        if lstat(path, &st) != 0 { return errno == ENOENT ? .rows([]) : .unreadable }
        if (st.st_mode & S_IFMT) != S_IFREG { return .unreadable }
        guard let data = FileManager.default.contents(atPath: path), case let .success(doc) = StrictJSON.parse([UInt8](data)),
              doc.member("format")?.stringValue == "asom-peers/1", let arr = doc.member("rows")?.elements else { return .unreadable }
        var rows: [StoredRow] = []
        for r in arr {
            guard let nodeId = r.member("pin")?.stringValue, let pin = Pin.fromNodeId(nodeId), let label = r.member("label")?.stringValue,
                  let platform = r.member("platform")?.stringValue, let clazz = r.member("clazz")?.stringValue, let status = r.member("status")?.intValue,
                  let scopes = r.member("inboundScopes")?.stringValue, let re = r.member("routeEnabled")?.intValue, let rc = r.member("routeCeiling")?.stringValue,
                  case let .bool(cbp)? = r.member("confirmedByPeer"), let reason = r.member("statusReason")?.stringValue, let at = r.member("statusChangedAt")?.intValue else { return .unreadable }
            var transcript: [UInt8]?
            if let t = r.member("pairTranscript"), !t.isNull {
                guard let s = t.stringValue, let b = Base64Strict.decodeURLNoPad(s) else { return .unreadable }
                transcript = b
            }
            rows.append(StoredRow(pin: pin, label: label, platform: platform, clazz: clazz, status: Int(status), inboundScopesJson: scopes, routeEnabled: Int(re), routeCeiling: rc,
                                  pairTranscript: transcript, confirmedByPeer: cbp, statusReason: reason, statusChangedAt: at))
        }
        return .rows(rows)
    }

    private func encode(_ rows: [StoredRow]) -> [UInt8] {
        let arr: [JValue] = rows.map { r in
            jo([("pin", js(r.pin.nodeId)), ("label", js(r.label)), ("platform", js(r.platform)), ("clazz", js(r.clazz)), ("status", .int(Int64(r.status))),
                ("inboundScopes", js(r.inboundScopesJson)), ("routeEnabled", .int(Int64(r.routeEnabled))), ("routeCeiling", js(r.routeCeiling)),
                ("pairTranscript", r.pairTranscript.map { js(Base64Strict.encodeURL($0)) } ?? .null), ("confirmedByPeer", .bool(r.confirmedByPeer)),
                ("statusReason", js(r.statusReason)), ("statusChangedAt", .int(r.statusChangedAt))])
        }
        return (try? JCS.serialize(jo([("format", js("asom-peers/1")), ("rows", .array(arr))]))) ?? []
    }

    private func jo(_ m: [(String, JValue)]) -> JValue { .object(m.map { JMember(name: $0.0, value: $0.1) }) }
    private func js(_ s: String) -> JValue { .string(s) }

    private func store(_ rows: [StoredRow]) -> Bool {
        if failWritesForTests { return false }
        var st = stat()
        if lstat(path, &st) == 0, (st.st_mode & S_IFMT) != S_IFREG { return false }
        let dir = (path as NSString).deletingLastPathComponent
        let tmp = path + ".tmp.\(getpid())"
        let fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { return false }
        let bytes = encode(rows)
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
        let dfd = open(dir.isEmpty ? "." : dir, O_RDONLY)
        if dfd >= 0 { _ = fsync(dfd); close(dfd) }
        return true
    }

    public func read(_ pin: Pin) throws -> StoreRead {
        lock.withLock {
            switch load() {
            case .unreadable: return .unreadable
            case let .rows(rows): return rows.first(where: { $0.pin.nodeId == pin.nodeId }).map { .present($0) } ?? .absent
            }
        }
    }

    public func write(_ row: StoredRow) throws -> Bool {
        lock.withLock {
            guard case var .rows(rows) = load() else { return false }
            if let i = rows.firstIndex(where: { $0.pin.nodeId == row.pin.nodeId }) { rows[i] = row } else { rows.append(row) }
            return store(rows)
        }
    }

    public func delete(_ pin: Pin) throws -> Bool {
        lock.withLock {
            guard case var .rows(rows) = load() else { return false }
            rows.removeAll { $0.pin.nodeId == pin.nodeId }
            return store(rows)
        }
    }

    public func pins() -> [Pin] {
        lock.withLock {
            if case let .rows(rows) = load() { return rows.map(\.pin) }
            return []
        }
    }

    /// Test seam: make every write report failure.
    public func setFailWrites(_ v: Bool) { lock.withLock { failWritesForTests = v } }
}
