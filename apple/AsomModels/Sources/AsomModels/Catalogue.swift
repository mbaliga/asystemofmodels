import Foundation

// Catalogue schema, Swift twin of core/catalogue CatalogueDto.kt. Unknown keys are ignored (JSONDecoder default).
// The S2 additions are all optional and named exactly as in the Kotlin DTO (incl. shaSource, kvBytesPerToken).

public enum CatalogueError: Error, Equatable, Sendable {
    case unsupportedVersion(Int)
    case malformed(String)
}

public struct Catalogue: Decodable, Sendable, Equatable {
    public let version: Int
    public let updatedAt: String
    public let providers: [ProviderEntry]
    public let models: [ModelEntry]

    private enum CodingKeys: String, CodingKey { case version, updatedAt, providers, models }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decode(Int.self, forKey: .version)
        updatedAt = try c.decode(String.self, forKey: .updatedAt)
        providers = try c.decodeIfPresent([ProviderEntry].self, forKey: .providers) ?? []
        models = try c.decodeIfPresent([ModelEntry].self, forKey: .models) ?? []
    }

    public init(version: Int, updatedAt: String, providers: [ProviderEntry], models: [ModelEntry]) {
        self.version = version
        self.updatedAt = updatedAt
        self.providers = providers
        self.models = models
    }

    public func model(_ id: String) -> ModelEntry? { models.first { $0.id == id } }

    /// Parses catalogue JSON. The schema version must be 1.
    public static func parse(_ data: Data) throws -> Catalogue {
        let cat: Catalogue
        do {
            cat = try JSONDecoder().decode(Catalogue.self, from: data)
        } catch {
            throw CatalogueError.malformed(String(describing: error))
        }
        guard cat.version == 1 else { throw CatalogueError.unsupportedVersion(cat.version) }
        return cat
    }
}

public struct AuthSpec: Decodable, Sendable, Equatable {
    public let type: String
}

public struct RateLimit: Decodable, Sendable, Equatable {
    public let rpm: Int?
    public let rpd: Int?
}

public struct Pricing: Decodable, Sendable, Equatable {
    public let inPerMTok: Double
    public let outPerMTok: Double
}

public struct ProviderEntry: Decodable, Sendable, Equatable {
    public let id: String
    public let displayName: String
    public let kind: String
    public let baseUrl: String
    public let auth: AuthSpec
    public let trainsOnData: Bool
    public let programmaticAllowed: Bool
    public let rate: RateLimit?
    public let pricing: [String: Pricing]
    public let models: [String]

    private enum CodingKeys: String, CodingKey {
        case id, displayName, kind, baseUrl, auth, trainsOnData, programmaticAllowed, rate, pricing, models
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        displayName = try c.decode(String.self, forKey: .displayName)
        kind = try c.decode(String.self, forKey: .kind)
        baseUrl = try c.decode(String.self, forKey: .baseUrl)
        auth = try c.decode(AuthSpec.self, forKey: .auth)
        trainsOnData = try c.decode(Bool.self, forKey: .trainsOnData)
        programmaticAllowed = try c.decode(Bool.self, forKey: .programmaticAllowed)
        rate = try c.decodeIfPresent(RateLimit.self, forKey: .rate)
        pricing = try c.decodeIfPresent([String: Pricing].self, forKey: .pricing) ?? [:]
        models = try c.decodeIfPresent([String].self, forKey: .models) ?? []
    }
}

public struct ModelFile: Decodable, Sendable, Equatable {
    public let url: String
    public let sha256: String
    public let bytes: Int64
    public let quant: String?
    /// 40-hex source revision; must equal the one inside `url` for one-click.
    public let revision: String?
    /// Only "gguf" is one-clickable.
    public let format: String?
    /// f16 KV cache bytes per token, derived from GGUF metadata.
    public let kvBytesPerToken: Int64?
    /// Allowed download hosts; a leading "*." means a suffix match.
    public let hosts: [String]
    /// "hashed" (computed by us) or "hf-reported" (Hugging Face x-linked-etag only).
    public let shaSource: String?

    private enum CodingKeys: String, CodingKey {
        case url, sha256, bytes, quant, revision, format, kvBytesPerToken, hosts, shaSource
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        url = try c.decode(String.self, forKey: .url)
        sha256 = try c.decode(String.self, forKey: .sha256)
        bytes = try c.decode(Int64.self, forKey: .bytes)
        quant = try c.decodeIfPresent(String.self, forKey: .quant)
        revision = try c.decodeIfPresent(String.self, forKey: .revision)
        format = try c.decodeIfPresent(String.self, forKey: .format)
        kvBytesPerToken = try c.decodeIfPresent(Int64.self, forKey: .kvBytesPerToken)
        hosts = try c.decodeIfPresent([String].self, forKey: .hosts) ?? []
        shaSource = try c.decodeIfPresent(String.self, forKey: .shaSource)
    }

    /// A copy with a different sha256 (used only by the DEBUG tamper test hook in the app and by tests).
    public func withSha256(_ newSha: String) -> ModelFile {
        ModelFile(url: url, sha256: newSha, bytes: bytes, quant: quant, revision: revision, format: format,
                  kvBytesPerToken: kvBytesPerToken, hosts: hosts, shaSource: shaSource)
    }

    public init(url: String, sha256: String, bytes: Int64, quant: String? = nil, revision: String? = nil,
                format: String? = nil, kvBytesPerToken: Int64? = nil, hosts: [String] = [], shaSource: String? = nil) {
        self.url = url
        self.sha256 = sha256
        self.bytes = bytes
        self.quant = quant
        self.revision = revision
        self.format = format
        self.kvBytesPerToken = kvBytesPerToken
        self.hosts = hosts
        self.shaSource = shaSource
    }
}

/// One-click metadata. `starterFor` entries use the grammar `<class>[:<os>[-<arch>]]`.
public struct OneClick: Decodable, Sendable, Equatable {
    public let starterFor: [String]
    public let order: Int

    private enum CodingKeys: String, CodingKey { case starterFor, order }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        starterFor = try c.decodeIfPresent([String].self, forKey: .starterFor) ?? []
        order = try c.decodeIfPresent(Int.self, forKey: .order) ?? 0
    }
}

public struct ModelEntry: Decodable, Sendable, Equatable {
    public let id: String
    public let family: String
    public let kind: String
    public let ctx: Int64?
    public let rank: Int?
    public let files: [ModelFile]
    public let licence: String?
    /// model-author | llama.cpp-org | third-party-quantiser.
    public let publisher: String?
    public let params: Int64?
    public let deviceClasses: [String]
    public let oneClick: OneClick?
    public let chatTemplate: String?
    /// RAM needed at nCtx 2048, see RamRule.
    public let minRamBytes: Int64?
    /// CI-only models are never offered to users.
    public let ciOnly: Bool

    private enum CodingKeys: String, CodingKey {
        case id, family, kind, ctx, rank, files, licence, publisher, params, deviceClasses, oneClick, chatTemplate
        case minRamBytes, ciOnly
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        family = try c.decode(String.self, forKey: .family)
        kind = try c.decode(String.self, forKey: .kind)
        ctx = try c.decodeIfPresent(Int64.self, forKey: .ctx)
        rank = try c.decodeIfPresent(Int.self, forKey: .rank)
        files = try c.decodeIfPresent([ModelFile].self, forKey: .files) ?? []
        licence = try c.decodeIfPresent(String.self, forKey: .licence)
        publisher = try c.decodeIfPresent(String.self, forKey: .publisher)
        params = try c.decodeIfPresent(Int64.self, forKey: .params)
        deviceClasses = try c.decodeIfPresent([String].self, forKey: .deviceClasses) ?? []
        oneClick = try c.decodeIfPresent(OneClick.self, forKey: .oneClick)
        chatTemplate = try c.decodeIfPresent(String.self, forKey: .chatTemplate)
        minRamBytes = try c.decodeIfPresent(Int64.self, forKey: .minRamBytes)
        ciOnly = try c.decodeIfPresent(Bool.self, forKey: .ciOnly) ?? false
    }

    /// True for a quantiser that is not the model's author (shown as "third-party build").
    public var isThirdPartyBuild: Bool { publisher == "third-party-quantiser" }

    /// A copy whose first file has a different sha256 (DEBUG tamper hook and tests).
    public func replacingFirstFileSha256(_ sha: String) -> ModelEntry {
        var copy = self
        if let first = files.first {
            var newFiles = files
            newFiles[0] = first.withSha256(sha)
            copy = ModelEntry(copying: self, files: newFiles)
        }
        return copy
    }

    private init(copying o: ModelEntry, files: [ModelFile]) {
        id = o.id; family = o.family; kind = o.kind; ctx = o.ctx; rank = o.rank; self.files = files
        licence = o.licence; publisher = o.publisher; params = o.params; deviceClasses = o.deviceClasses
        oneClick = o.oneClick; chatTemplate = o.chatTemplate; minRamBytes = o.minRamBytes; ciOnly = o.ciOnly
    }
}
