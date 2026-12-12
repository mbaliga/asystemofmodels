// Proof, SAS and transcript EXACTLY as trust.md 4.5. `pin_S` is always the pin of the chain TLS presented, never a value from a message.
//
//   proof      = HMAC-SHA256(key = secret, msg = "asom-pair-v1/proof" || 0x00 || pin_D || pin_S || nonce_S)
//   SAS        = uint32_be(SHA-256("asom-pair-v1/sas" || 0x00 || pin_D || pin_S || nonce_S || nonce_D)[0..4]) mod 1_000_000
//   transcript = SHA-256("asom-pair-v1/transcript" || 0x00 || pin_D || pin_S || nonce_S || nonce_D)
//   commitment = SHA-256("asom-pair-v1/commit" || 0x00 || nonce_S)       (R4-T-10: S commits before D chooses nonce_D)
//
// S has no `locSeed`: the mDNS locate is not built in S3 (OD-S3-3), and a received `locSeed` is dropped like any unknown member.

public enum PairCrypto {
    public static let secretLength = 32
    public static let nonceLength = 32

    private static func label(_ s: String) -> [UInt8] { Array(s.utf8) + [0] }

    public static func proof(secret: [UInt8], pinD: Pin, pinS: Pin, nonceS: [UInt8]) -> [UInt8] {
        precondition(secret.count == secretLength && nonceS.count == nonceLength)
        return Hashes.hmacSHA256(key: secret, message: label("asom-pair-v1/proof") + pinD.bytes() + pinS.bytes() + nonceS)
    }

    /// A proof of any other length is invalid, never an error.
    public static func proofValid(secret: [UInt8], pinD: Pin, pinS: Pin, nonceS: [UInt8], presented: [UInt8]) -> Bool {
        presented.count == 32 && Hashes.constantTimeEquals(proof(secret: secret, pinD: pinD, pinS: pinS, nonceS: nonceS), presented)
    }

    private static func input(_ which: String, _ pinD: Pin, _ pinS: Pin, _ nonceS: [UInt8], _ nonceD: [UInt8]) -> [UInt8] {
        precondition(nonceS.count == nonceLength && nonceD.count == nonceLength)
        return label(which) + pinD.bytes() + pinS.bytes() + nonceS + nonceD
    }

    /// The six digits as a number, 0..999999.
    public static func sasNumber(pinD: Pin, pinS: Pin, nonceS: [UInt8], nonceD: [UInt8]) -> Int {
        let h = Hashes.sha256(input("asom-pair-v1/sas", pinD, pinS, nonceS, nonceD))
        let u = (UInt32(h[0]) << 24) | (UInt32(h[1]) << 16) | (UInt32(h[2]) << 8) | UInt32(h[3])
        return Int(u % 1_000_000)
    }

    /// Two groups of three digits, zero-padded: `865 412`.
    public static func sas(pinD: Pin, pinS: Pin, nonceS: [UInt8], nonceD: [UInt8]) -> String {
        let n = String(sasNumber(pinD: pinD, pinS: pinS, nonceS: nonceS, nonceD: nonceD))
        let s = String(repeating: "0", count: 6 - n.count) + n
        return String(s.prefix(3)) + " " + String(s.suffix(3))
    }

    public static func transcript(pinD: Pin, pinS: Pin, nonceS: [UInt8], nonceD: [UInt8]) -> [UInt8] {
        Hashes.sha256(input("asom-pair-v1/transcript", pinD, pinS, nonceS, nonceD))
    }

    public static func transcriptMatches(expected: [UInt8], presented: [UInt8]) -> Bool { presented.count == 32 && Hashes.constantTimeEquals(expected, presented) }

    /// The R3 commitment S sends in `PAIR_HELLO.nonceS` and later opens.
    public static func commitNonce(_ nonceS: [UInt8]) -> [UInt8] {
        precondition(nonceS.count == nonceLength)
        return Hashes.sha256(label("asom-pair-v1/commit") + nonceS)
    }

    /// Whether `revealed` opens `commitment`. Any size other than 32 on either side is a mismatch, never an error.
    public static func commitmentOpens(commitment: [UInt8], revealed: [UInt8]) -> Bool {
        commitment.count == 32 && revealed.count == nonceLength && Hashes.constantTimeEquals(commitNonce(revealed), commitment)
    }

    /// The six digits a person typed against the SAS. Spaces and no-break spaces are ignored; anything but exactly six digits is a mismatch.
    public static func typedCodeMatches(sas: String, typed: String) -> Bool {
        let want = Array(sas.utf8.filter { $0 >= 0x30 && $0 <= 0x39 })
        let got = Array(typed.unicodeScalars.filter { $0 != " " && $0 != "\u{00A0}" }.map { $0 })
        guard want.count == 6, got.count == 6, got.allSatisfy({ $0.value >= 0x30 && $0.value <= 0x39 }) else { return false }
        return Hashes.constantTimeEquals(want, got.map { UInt8($0.value) })
    }
}
