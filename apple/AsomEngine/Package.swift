// swift-tools-version: 6.0
//
// AsomEngine: Swift API over the pinned llama.cpp engine (engine/llama.lock) for iOS, macOS and watchOS.
//
// The native artifacts are OPTIONAL at manifest time. SwiftPM validates every binaryTarget path even under
// a platform condition, and apple-app.yml (S1) never builds artifacts, so a binaryTarget is declared only
// when its xcframework exists under Artifacts/. With neither present the package resolves and builds as a
// STUB (every load/generate throws AsomEngineError.engineAbsent, info.backend == "absent").
//
//   Artifacts/llama.xcframework       iOS device + simulator + macOS   (scripts/build_xcframework.sh)
//   Artifacts/LlamaWatch.xcframework  watchOS device + simulator       (scripts/build_watch.sh, spike S2-W1)
//
// ASOM_ENGINE_FORCE_STUB=1 forces both off (used by the stub CI job and by StubTests).
// SwiftPM can cache the manifest result: after adding or removing Artifacts/ run `swift package reset`
// (CI always uses a fresh checkout).
//
// UNVERIFIED: the authoring container has no Swift toolchain. First proof is .github/workflows/apple-engine.yml.

import Foundation
import PackageDescription

let packageDir = Context.packageDirectory
let forceStub = Context.environment["ASOM_ENGINE_FORCE_STUB"] == "1"
let hasMain = !forceStub && FileManager.default.fileExists(atPath: packageDir + "/Artifacts/llama.xcframework")
let hasWatch = !forceStub && FileManager.default.fileExists(atPath: packageDir + "/Artifacts/LlamaWatch.xcframework")

var binaryTargets: [Target] = []
var engineDependencies: [Target.Dependency] = []
if hasMain {
    binaryTargets.append(.binaryTarget(name: "llama", path: "Artifacts/llama.xcframework"))
    engineDependencies.append(.target(name: "llama", condition: .when(platforms: [.iOS, .macOS])))
}
if hasWatch {
    binaryTargets.append(.binaryTarget(name: "LlamaWatch", path: "Artifacts/LlamaWatch.xcframework"))
    engineDependencies.append(.target(name: "LlamaWatch", condition: .when(platforms: [.watchOS])))
}

let package = Package(
    name: "AsomEngine",
    platforms: [.iOS(.v17), .macOS(.v14), .watchOS(.v10)],
    products: [
        .library(name: "AsomEngine", targets: ["AsomEngine"]),
    ],
    targets: binaryTargets + [
        .target(
            name: "AsomEngine",
            dependencies: engineDependencies,
            // Swift 5 language mode for the C-interop target (raw llama.cpp pointers, a C abort callback).
            // The public API is Sendable-clean so Swift 6 clients compile against it.
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
        .testTarget(
            name: "AsomEngineTests",
            dependencies: ["AsomEngine"],
            resources: [.copy("Resources")],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
        .testTarget(
            name: "StubTests",
            dependencies: ["AsomEngine"],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
        .testTarget(
            name: "LogicTests",
            dependencies: ["AsomEngine"],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
    ]
)
