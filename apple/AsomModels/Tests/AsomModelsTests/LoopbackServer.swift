import Foundation
#if canImport(Glibc)
import Glibc
#elseif canImport(Darwin)
import Darwin
#endif

/// A tiny HTTP/1.1 server on 127.0.0.1 (the only place cleartext is used, tests only). One thread per connection,
/// `Connection: close`, Content-Length bodies. Enough to script 302 chains, Range, truncation and 404.
final class LoopbackServer: @unchecked Sendable {
    struct Request {
        let path: String
        let range: String?
    }

    struct Response {
        var status: Int
        var headers: [(String, String)] = []
        var body = Data()
        /// Content-Length to advertise; nil = body.count.
        var declaredLength: Int?
        /// Send only this many body bytes, then close the socket (the client sees a premature EOF).
        var closeAfter: Int?
    }

    private let handler: @Sendable (Request) -> Response
    private var listenFd: Int32 = -1
    private(set) var port: UInt16 = 0

    init(handler: @escaping @Sendable (Request) -> Response) {
        self.handler = handler
    }

    func start() throws {
        signal(SIGPIPE, SIG_IGN)
        #if canImport(Glibc)
        let streamType = Int32(SOCK_STREAM.rawValue)
        #else
        let streamType = SOCK_STREAM
        #endif
        let fd = socket(AF_INET, streamType, 0)
        guard fd >= 0 else { throw NSError(domain: "LoopbackServer", code: 1) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0, listen(fd, 16) == 0 else {
            close(fd)
            throw NSError(domain: "LoopbackServer", code: 2)
        }
        var out = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &out) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &len) }
        }
        port = UInt16(bigEndian: out.sin_port)
        listenFd = fd
        Thread.detachNewThread { [weak self] in self?.acceptLoop(fd) }
    }

    func stop() {
        let fd = listenFd
        listenFd = -1
        if fd >= 0 {
            shutdown(fd, Int32(SHUT_RDWR))
            close(fd)
        }
    }

    private func acceptLoop(_ fd: Int32) {
        while true {
            let client = accept(fd, nil, nil)
            if client < 0 { return }
            Thread.detachNewThread { [weak self] in self?.serve(client) }
        }
    }

    private func serve(_ client: Int32) {
        defer { close(client) }
        var buffer = Data()
        var chunk = [UInt8](repeating: 0, count: 4096)
        while buffer.range(of: Data("\r\n\r\n".utf8)) == nil {
            let n = recv(client, &chunk, chunk.count, 0)
            if n <= 0 { return }
            buffer.append(contentsOf: chunk[0..<n])
            if buffer.count > 65536 { return }
        }
        guard let text = String(data: buffer, encoding: .utf8) else { return }
        let lines = text.components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ")
        guard first.count >= 2 else { return }
        var range: String?
        for l in lines.dropFirst() where l.lowercased().hasPrefix("range:") {
            range = l.dropFirst("range:".count).trimmingCharacters(in: .whitespaces)
        }
        let response = handler(Request(path: String(first[1]), range: range))
        var head = "HTTP/1.1 \(response.status) X\r\n"
        for (k, v) in response.headers { head += "\(k): \(v)\r\n" }
        head += "Content-Length: \(response.declaredLength ?? response.body.count)\r\nConnection: close\r\n\r\n"
        send(client, Data(head.utf8))
        let body = response.closeAfter.map { Data(response.body.prefix($0)) } ?? response.body
        var offset = 0
        while offset < body.count {
            let end = min(offset + 16384, body.count)
            if !send(client, body.subdata(in: offset..<end)) { return }
            offset = end
        }
        // A killed transfer: let the client consume what was sent before the connection drops, as on a real network
        // (Darwin's URLSession reported the early close before delivering the buffered body; CI 2026-12-09).
        if response.closeAfter != nil { Thread.sleep(forTimeInterval: 0.5) }
    }

    @discardableResult
    private func send(_ client: Int32, _ data: Data) -> Bool {
        var sent = 0
        while sent < data.count {
            let n = data.withUnsafeBytes { raw -> Int in
                Glibc_or_Darwin_send(client, raw.baseAddress! + sent, data.count - sent)
            }
            if n <= 0 { return false }
            sent += n
        }
        return true
    }
}

private func Glibc_or_Darwin_send(_ fd: Int32, _ ptr: UnsafeRawPointer, _ count: Int) -> Int {
    #if canImport(Glibc)
    return Glibc.send(fd, ptr, count, Int32(MSG_NOSIGNAL))
    #else
    return Darwin.send(fd, ptr, count, 0)
    #endif
}
