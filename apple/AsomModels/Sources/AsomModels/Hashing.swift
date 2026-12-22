import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// Streaming SHA-256 (CryptoKit on Apple, swift-crypto on Linux).
struct StreamingSHA256 {
    private var hasher = SHA256()

    mutating func update(_ data: Data) {
        hasher.update(data: data)
    }

    /// Lowercase hex digest. Consumes a copy, so the stream can still be extended.
    func hexDigest() -> String {
        let digest = hasher.finalize()
        return digest.map { byte in
            let h = String(byte, radix: 16)
            return h.count == 1 ? "0" + h : h
        }.joined()
    }
}

enum FileHashing {
    /// SHA-256 of a whole file, read in 64 KiB chunks.
    static func sha256Hex(of fileUrl: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: fileUrl)
        defer { try? handle.close() }
        var hasher = StreamingSHA256()
        while true {
            guard let chunk = try handle.read(upToCount: 64 * 1024), !chunk.isEmpty else { break }
            hasher.update(chunk)
        }
        return hasher.hexDigest()
    }
}
