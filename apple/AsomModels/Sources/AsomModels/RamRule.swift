import Foundation

/// THE one RAM rule (S2), Swift twin of core/catalogue RamRule.kt. Same constants, same permille table.
/// need = weights bytes + nCtx * kvBytesPerToken (f16 KV cache) + 300 MiB runtime overhead.
///
/// NOTE: apple/AsomEngine exports its own `RamRule` (UInt64 API). Code that imports both modules must qualify
/// this one as `AsomModels.RamRule`.
public enum RamRule {
    public static let mib: Int64 = 1 << 20
    public static let overheadBytes: Int64 = 300 * mib

    /// The nCtx at which the catalogue `minRamBytes` is stated (also the engine default).
    public static let catalogueNCtx: Int = 2048

    /// Free storage margin required on top of the file size.
    public static let storageMarginBytes: Int64 = 64 * mib

    public static func need(bytes: Int64, kvBytesPerToken: Int64, nCtx: Int) -> Int64 {
        bytes + Int64(nCtx) * kvBytesPerToken + overheadBytes
    }

    /// Context length used by fit and the engine guard: 1024 for watch, 2048 for every other class.
    public static func classNCtx(_ deviceClass: String) -> Int { deviceClass == "watch" ? 1024 : 2048 }

    public static func roundUpToMiB(_ value: Int64) -> Int64 { (value + mib - 1) / mib * mib }

    /// Fraction of total RAM a model may use, in permille (OD-S2-4 assumption).
    public static func permille(_ deviceClass: String) -> Int64 {
        switch deviceClass {
        case "watch": return 600
        case "phone", "tablet": return 700
        default: return 750
        }
    }
}

/// What the host reports about itself. `availableAppBytes` is the per-app memory limit when the platform exposes one
/// (iOS and watchOS: os_proc_available_memory()).
public struct DeviceProfile: Codable, Sendable, Equatable {
    public var deviceClass: String
    public var os: String
    public var arch: String
    public var totalRamBytes: Int64
    public var freeStorageBytes: Int64
    public var availableAppBytes: Int64?

    public init(deviceClass: String, os: String, arch: String, totalRamBytes: Int64, freeStorageBytes: Int64,
                availableAppBytes: Int64? = nil) {
        self.deviceClass = deviceClass
        self.os = os
        self.arch = arch
        self.totalRamBytes = totalRamBytes
        self.freeStorageBytes = freeStorageBytes
        self.availableAppBytes = availableAppBytes
    }
}

public struct Fit: Sendable, Equatable {
    public let ok: Bool
    public let reasons: [String]
    /// RAM need at the class nCtx, or nil when it cannot be computed (no file / no kvBytesPerToken).
    public let needBytes: Int64?
}

public enum ModelFit {
    public static func evaluate(_ model: ModelEntry, _ profile: DeviceProfile) -> Fit {
        var reasons: [String] = []
        let file = model.files.first
        if !model.deviceClasses.contains(profile.deviceClass) {
            reasons.append("device class '\(profile.deviceClass)' is not supported by this model")
        }
        guard let file = file else {
            reasons.append("model has no downloadable file")
            return Fit(ok: false, reasons: reasons, needBytes: nil)
        }
        guard let kv = file.kvBytesPerToken else {
            reasons.append("kvBytesPerToken missing: RAM need cannot be computed")
            return Fit(ok: false, reasons: reasons, needBytes: nil)
        }
        let need = RamRule.need(bytes: file.bytes, kvBytesPerToken: kv, nCtx: RamRule.classNCtx(profile.deviceClass))
        let permille = RamRule.permille(profile.deviceClass)
        let limit = profile.totalRamBytes * permille / 1000
        if need > limit {
            reasons.append("needs \(need) bytes of RAM, limit is \(limit) (\(permille) permille of total)")
        }
        if let appLimit = profile.availableAppBytes, need > appLimit {
            reasons.append("needs \(need) bytes of RAM, per-app limit is \(appLimit)")
        }
        let storageNeed = file.bytes + RamRule.storageMarginBytes
        if profile.freeStorageBytes < storageNeed {
            reasons.append("needs \(storageNeed) bytes of free storage, \(profile.freeStorageBytes) available")
        }
        return Fit(ok: reasons.isEmpty, reasons: reasons, needBytes: need)
    }
}
