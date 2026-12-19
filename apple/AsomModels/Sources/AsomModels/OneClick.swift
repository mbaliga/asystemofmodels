import Foundation

/// A model rejected from one-click, with every reason. Parsing never fails on these.
public struct Rejected: Sendable, Equatable {
    public let id: String
    public let reasons: [String]
}

/// One row of the one-click list.
public struct OneClickItem: Sendable, Equatable {
    public let entry: ModelEntry
    public let fit: Fit
    public let isStarter: Bool
}

/// Host allow-list matching: a leading `*.` means a (proper) suffix match.
public enum HostPattern {
    public static func matches(_ host: String, _ patterns: [String]) -> Bool {
        let h = host.lowercased()
        return patterns.contains { p in
            let pat = p.lowercased()
            if pat.hasPrefix("*.") {
                let suffix = String(pat.dropFirst())
                return h.hasSuffix(suffix) && h.count > pat.count - 1
            }
            return h == pat
        }
    }
}

/// One-click validation, listing and starter selection (S2). Twin of OneClickCatalogue.kt.
public enum OneClickCatalogue {
    public static let allowedLicences: Set<String> = ["Apache-2.0", "MIT"]
    public static let allowedHost = "huggingface.co"

    public struct Result: Sendable, Equatable {
        public let valid: [ModelEntry]
        public let rejected: [Rejected]
    }

    private static func isHex(_ s: String, count: Int) -> Bool {
        s.utf8.count == count && s.utf8.allSatisfy { ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102) }
    }

    public static func validate(_ catalogue: Catalogue) -> Result {
        var valid: [ModelEntry] = []
        var rejected: [Rejected] = []
        for m in catalogue.models where !m.files.isEmpty {
            let reasons = reasonsFor(m)
            if reasons.isEmpty { valid.append(m) } else { rejected.append(Rejected(id: m.id, reasons: reasons)) }
        }
        return Result(valid: valid, rejected: rejected)
    }

    public static func reasonsFor(_ m: ModelEntry) -> [String] {
        var r: [String] = []
        if !m.ciOnly, m.licence == nil || !allowedLicences.contains(m.licence!) {
            r.append("licence '\(m.licence ?? "null")' is not in the one-click allow-list \(allowedLicences.sorted())")
        }
        guard let f = m.files.first else { return ["no files"] }
        let rev = f.revision
        if rev == nil || !isHex(rev!, count: 40) { r.append("revision must be 40 lowercase hex") }
        let url = URL(string: f.url)
        if url == nil || url!.scheme != "https" {
            r.append("url must be https")
        } else if url!.host?.lowercased() != allowedHost {
            r.append("url host '\(url!.host ?? "")' must be \(allowedHost)")
        }
        if let url = url, rev == nil || !url.path.contains("/resolve/\(rev!)/") {
            r.append("url must contain /resolve/<revision>/ equal to files[0].revision (never /main/)")
        }
        if !isHex(f.sha256, count: 64) { r.append("sha256 must be 64 lowercase hex") }
        if f.bytes <= 0 { r.append("bytes must be > 0") }
        if f.format != "gguf" { r.append("format must be gguf") }
        if f.hosts.isEmpty { r.append("hosts must be non-empty") }
        if let kv = f.kvBytesPerToken {
            let expected = RamRule.roundUpToMiB(RamRule.need(bytes: f.bytes, kvBytesPerToken: kv, nCtx: RamRule.catalogueNCtx))
            if m.minRamBytes != expected {
                r.append("minRamBytes \(m.minRamBytes.map(String.init) ?? "null") != RamRule at nCtx \(RamRule.catalogueNCtx) rounded up to MiB (\(expected))")
            }
        } else {
            r.append("kvBytesPerToken missing")
        }
        return r
    }

    /// Valid one-click entries sorted by `oneClick.order` then id, each with its fit on `profile`.
    /// Entries that do not fit are included (fit.ok == false, with reasons) so a UI can show them disabled.
    /// CI-only entries appear only with `includeCiOnly`.
    public static func list(_ catalogue: Catalogue, _ profile: DeviceProfile, includeCiOnly: Bool = false) -> [OneClickItem] {
        let entries = validate(catalogue).valid
            .filter { $0.oneClick != nil && (includeCiOnly || !$0.ciOnly) }
            .sorted { a, b in
                let oa = a.oneClick!.order, ob = b.oneClick!.order
                return oa != ob ? oa < ob : a.id < b.id
            }
        var fits: [String: Fit] = [:]
        for e in entries { fits[e.id] = ModelFit.evaluate(e, profile) }
        let fitting = entries.filter { fits[$0.id]!.ok && !$0.ciOnly }
        let starter = pickStarter(fitting, profile)
        return entries.map { OneClickItem(entry: $0, fit: fits[$0.id]!, isStarter: $0.id == starter?.id) }
    }

    /// Among fitting entries with a matching `starterFor`, the most specific match (class < class:os < class:os-arch),
    /// ties by order (the list is already sorted); else the first fitting entry.
    private static func pickStarter(_ fitting: [ModelEntry], _ profile: DeviceProfile) -> ModelEntry? {
        var best: ModelEntry?
        var bestSpec = 0
        for e in fitting {
            let spec = e.oneClick!.starterFor.map { specificity($0, profile) }.max() ?? 0
            if spec > bestSpec {
                best = e
                bestSpec = spec
            }
        }
        return best ?? fitting.first
    }

    private static let knownOs: Set<String> = [
        "android", "wearos", "ios", "ipados", "watchos", "macos", "windows", "linux", "ubuntu-touch",
    ]
    private static let knownArchSuffixes = ["-x86_64", "-aarch64"]

    /// 0 = no match, 1 = class, 2 = class:os, 3 = class:os-arch. The part after ':' is parsed against the known os ids
    /// (some contain a dash, e.g. ubuntu-touch), then against a known arch suffix; never split on the first dash.
    public static func specificity(_ rule: String, _ profile: DeviceProfile) -> Int {
        let parts = rule.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false).map(String.init)
        if parts[0] != profile.deviceClass { return 0 }
        if parts.count == 1 { return 1 }
        let osArch = parts[1]
        if knownOs.contains(osArch) { return osArch == profile.os ? 2 : 0 }
        for suffix in knownArchSuffixes where osArch.hasSuffix(suffix) {
            let os = String(osArch.dropLast(suffix.count))
            return os == profile.os && String(suffix.dropFirst()) == profile.arch ? 3 : 0
        }
        return 0
    }
}
