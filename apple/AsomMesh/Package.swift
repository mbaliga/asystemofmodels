// swift-tools-version:6.0
// asom Apple mesh lane (S3 package s3-apple-mesh): the requester side of asom-mesh/1 for iPhone, iPad and Mac.
// Requester only: it never listens, never lends, never browses. UNSIGNED, not for release.
//
// Dependencies (pinned exact, each tag more than 14 days old on 2026-12-10; dates read from the tags' commits):
//   swift-certificates 1.21.2 (2026-11-20), swift-asn1 1.7.5 (2026-11-20).
//   swift-crypto: 3.15.1 ..< 5 on Linux only (our own targets); swift-certificates itself depends on swift-crypto on every platform.
import PackageDescription

let package = Package(
    name: "AsomMesh",
    platforms: [.macOS(.v14), .iOS(.v17)],
    products: [
        .library(name: "AsomMeshCore", targets: ["AsomMeshCore"]),
        .library(name: "AsomMeshTransport", targets: ["AsomMeshTransport"]),
        .library(name: "AsomMeshIdentity", targets: ["AsomMeshIdentity"]),
        .library(name: "AsomMeshClient", targets: ["AsomMeshClient"]),
        .executable(name: "asom-mesh-lines", targets: ["asom-mesh-lines"]),
    ],
    dependencies: [
        .package(url: "https://github.com/apple/swift-certificates.git", exact: "1.21.2"),
        .package(url: "https://github.com/apple/swift-asn1.git", exact: "1.7.5"),
        .package(url: "https://github.com/apple/swift-crypto.git", "3.15.1"..<"5.0.0"),
    ],
    targets: [
        .target(
            name: "AsomMeshCore",
            dependencies: [
                .product(name: "X509", package: "swift-certificates"),
                .product(name: "SwiftASN1", package: "swift-asn1"),
                .product(name: "Crypto", package: "swift-crypto", condition: .when(platforms: [.linux])),
            ]
        ),
        // Apple only: every file is wrapped in `#if canImport(Network)`, so the target is empty on Linux.
        .target(name: "AsomMeshTransport", dependencies: ["AsomMeshCore", "AsomMeshClient", "AsomMeshIdentity"]),
        .target(name: "AsomMeshIdentity", dependencies: ["AsomMeshCore"]),
        .target(name: "AsomMeshClient", dependencies: ["AsomMeshCore"]),
        // Lab vector runner (reads lab/conformance in place). Not a product of the shipped app: nothing links it.
        .target(name: "AsomMeshConformance", dependencies: ["AsomMeshCore"]),
        .executableTarget(name: "asom-mesh-lines", dependencies: ["AsomMeshConformance", "AsomMeshCore"]),
        .testTarget(name: "AsomMeshCoreTests", dependencies: ["AsomMeshCore", "AsomMeshConformance", "AsomMeshClient"]),
        // macOS only in practice (the tests skip themselves elsewhere): the JVM testkit lender integration.
        .testTarget(name: "AsomMeshIntegrationTests", dependencies: ["AsomMeshCore", "AsomMeshTransport", "AsomMeshIdentity", "AsomMeshClient"]),
    ]
)
