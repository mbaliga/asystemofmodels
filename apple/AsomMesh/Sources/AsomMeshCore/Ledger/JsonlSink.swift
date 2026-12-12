// The on-device ledger file (LAB_SPEC 7.5): one JCS row per line, UTF-8, `\n`; write then fsync per append; the append returns only after the fsync (F_FULLFSYNC on
// Apple, which asks the drive to flush too). It throws on failure: FAIL-CLOSED. Only process death is claimed, never power loss.
//
// Opening a file whose last byte is not `\n` truncates the torn tail (a write cut by process death; `append` never returned for it, so it was never reported durable)
// before the first append, so a new row can never merge onto it. An append that fails after any byte was written truncates the file back to its length before the append.
// A rollback that itself fails POISONS the sink: every later append throws until the file is reopened.
// The file is owner-only (0600). A symbolic link (or anything but a regular file) is refused: the open-time tail truncation would otherwise hit its target.
import Foundation

public final class JsonlSink: RowSink, @unchecked Sendable {
    public let path: String
    private let lock = NSLock()
    private var fd: Int32
    private var poisoned: String?
    private let force: (Int32) -> Bool

    public static let defaultForce: @Sendable (Int32) -> Bool = { fd in
        #if canImport(Darwin)
        return fcntl(fd, F_FULLFSYNC) == 0 || fsync(fd) == 0
        #else
        return fsync(fd) == 0
        #endif
    }

    public init(path: String, force: @escaping (Int32) -> Bool = JsonlSink.defaultForce) throws {
        self.path = path
        self.force = force
        var st = stat()
        if lstat(path, &st) == 0 {
            if (st.st_mode & S_IFMT) != S_IFREG { throw LedgerWriteError("the ledger path is not a regular file (a symbolic link or a directory is refused)") }
        } else if errno != ENOENT {
            throw LedgerWriteError("cannot stat the ledger path")
        }
        let f = open(path, O_RDWR | O_CREAT | O_NOFOLLOW, 0o600)
        guard f >= 0 else { throw LedgerWriteError("cannot open the ledger file (errno \(errno))") }
        var st2 = stat()
        if fstat(f, &st2) == 0, (st2.st_mode & 0o777) != 0o600 {
            if fchmod(f, 0o600) != 0 { close(f); throw LedgerWriteError("cannot restrict the ledger file to its owner") }
        }
        try JsonlSink.truncateTornTail(f)
        guard lseek(f, 0, SEEK_END) >= 0 else { close(f); throw LedgerWriteError("cannot seek the ledger file") }
        self.fd = f
    }

    deinit { if fd >= 0 { close(fd) } }

    public func closeFile() {
        lock.withLock {
            if fd >= 0 { close(fd) }
            fd = -1
        }
    }

    private static func truncateTornTail(_ f: Int32) throws {
        let size = lseek(f, 0, SEEK_END)
        if size <= 0 { return }
        let block = 8192
        var end = Int(size)
        var buf = [UInt8](repeating: 0, count: block)
        while end > 0 {
            let from = max(0, end - block)
            let n = buf.withUnsafeMutableBytes { pread(f, $0.baseAddress, end - from, off_t(from)) }
            if n < 0 { throw LedgerWriteError("cannot read the ledger tail") }
            var i = n - 1
            while i >= 0 {
                if buf[i] == 0x0A {
                    let keep = from + i + 1
                    if keep < Int(size), ftruncate(f, off_t(keep)) != 0 { throw LedgerWriteError("cannot truncate the torn tail") }
                    return
                }
                i -= 1
            }
            end = from
        }
        if ftruncate(f, 0) != 0 { throw LedgerWriteError("cannot truncate the torn tail") }
    }

    public func append(_ row: RouteRow) throws {
        let v = row.violations()
        if !v.isEmpty { throw LedgerWriteError("malformed row: \(v.joined(separator: "; "))") }
        try lock.withLock {
            if let p = poisoned { throw LedgerWriteError("sink poisoned by an earlier rollback failure: \(p)") }
            guard fd >= 0 else { throw LedgerWriteError("the ledger file is closed") }
            let line = row.toRowBytes() + [0x0A]
            let start = lseek(fd, 0, SEEK_END)
            var ok = start >= 0
            if ok {
                var off = 0
                while off < line.count {
                    let n = line.withUnsafeBytes { write(fd, $0.baseAddress! + off, line.count - off) }
                    if n <= 0 { ok = false; break }
                    off += n
                }
            }
            if ok { ok = force(fd) }
            if !ok {
                if start >= 0 {
                    if ftruncate(fd, start) != 0 { poisoned = "rollback failed" }
                } else {
                    poisoned = "could not locate the end of the file"
                }
                throw LedgerWriteError("append failed")
            }
        }
    }

    /// Every complete line must be a valid row. Bytes after the last `\n` are a torn tail: reported, never parsed and never counted as a row.
    public static func read(path: String) throws -> (rows: [RouteRow], tornTailBytes: Int) {
        let data = FileManager.default.contents(atPath: path) ?? Data()
        let bytes = [UInt8](data)
        var rows: [RouteRow] = []
        var start = 0
        var lineNo = 0
        for i in 0..<bytes.count where bytes[i] == 0x0A {
            lineNo += 1
            guard case let .success(v) = StrictJSON.parse(Array(bytes[start..<i])), let row = RouteRow.fromRow(v) else { throw LedgerWriteError("line \(lineNo) is not a row") }
            rows.append(row)
            start = i + 1
        }
        return (rows, bytes.count - start)
    }
}
