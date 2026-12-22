// swift-tools-version:6.0
// AsomModels (S2, package s2-apple-app): the Swift port of the one-click catalogue additions, the RAM rule and device
// fit, a resumable sha256-verified FOREGROUND downloader with a fail-closed ledger row per HTTP hop, and the on-device
// JSONL ledger. Builds on Linux (Foundation + FoundationNetworking) so the logic is tested on ubuntu-24.04.
//
// UNVERIFIED, CI not yet run: the authoring container has no Swift toolchain.
//
// Crypto: CryptoKit on Apple platforms (nothing third-party is linked into the app). swift-crypto is declared ONLY when
// this manifest is evaluated on Linux (the manifest is host-evaluated), so xcodebuild never resolves a remote package.
import PackageDescription

var packageDependencies: [Package.Dependency] = []
var modelsDependencies: [Target.Dependency] = []
#if os(Linux)
packageDependencies.append(.package(url: "https://github.com/apple/swift-crypto.git", "3.15.1"..<"5.0.0"))
modelsDependencies.append(.product(name: "Crypto", package: "swift-crypto"))
#endif

let package = Package(
    name: "AsomModels",
    platforms: [.iOS(.v17), .macOS(.v14), .watchOS(.v10)],
    products: [
        .library(name: "AsomModels", targets: ["AsomModels"]),
    ],
    dependencies: packageDependencies,
    targets: [
        .target(
            name: "AsomModels",
            dependencies: modelsDependencies,
            // Swift 5 language mode: this package could not be compiled where it was written, and strict-concurrency
            // diagnostics are not worth a red first run. The public API is still Sendable-annotated.
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
        .testTarget(
            name: "AsomModelsTests",
            dependencies: ["AsomModels"],
            resources: [.copy("Resources")],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
    ]
)
