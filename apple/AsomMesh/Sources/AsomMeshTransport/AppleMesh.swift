// The one place the Apple pieces are wired together for the app (s3-apple-app): identity, registry, endpoint book, ledger, Network.framework dialer, MeshClient.
// Evidence level: COMPILED BY CI ONLY (macos-26); never run on a device here.
#if canImport(Network) && canImport(Security) && canImport(CryptoKit)
import AsomMeshClient
import AsomMeshCore
import AsomMeshIdentity
import Foundation

public enum AppleMesh {
    public struct Files: Sendable {
        public let directory: String
        public var registry: String { directory + "/peers.json" }
        public var endpoints: String { directory + "/endpoints.json" }
        public var ledger: String { directory + "/mesh-ledger.jsonl" }
        public init(directory: String) { self.directory = directory }
    }

    /// Builds the client. The NIK is created here, at first mesh enable only (call this when the person turns the mesh on, never at launch). `directory` should sit
    /// in the app's data-protection class (complete until first unlock at least); the files inside are 0600.
    public static func makeClient(directory: String, deviceName: String, platform: Platform, appPairingId: String, softwareKeyFallback: Bool = true,
                                  foreground: @escaping @Sendable () -> Bool, meshEnabled: @escaping @Sendable () -> Bool) throws -> MeshClient {
        try FileManager.default.createDirectory(atPath: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let files = Files(directory: directory)
        let nik = try AppleNik.openOrCreate(allowSoftwareFallback: softwareKeyFallback)
        let leaf = AppleLeaf(nik: nik)
        let registry = PeerRegistry(FileRegistryStore(path: files.registry))
        let clock: @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
        let ledger = NodeLedger(nodeTag: nik.pin.nodeTag, sink: try JsonlSink(path: files.ledger), clock: clock)
        let dialer = NetworkPeerDialer(registry: registry, leaf: { try leaf.current(nowEpochSec: $0) }, clock: clock)
        let identity = RequesterIdentity(nodeId: nik.pin.nodeId, name: deviceName, platform: platform, keyTier: nik.keyTier, sw: "asom-apple/0.1.0")
        let client = MeshClient(config: .init(identity: identity, appPairingId: appPairingId, localAliasKey: try AppleSecrets.aliasKey()), registry: registry,
                                endpoints: EndpointBook(path: files.endpoints), node: ledger, dialer: dialer, foreground: foreground, meshEnabled: meshEnabled, clock: clock,
                                random: { AppleSecrets.randomBytes($0) })
        client.loadProviders()
        return client
    }
}
#endif
