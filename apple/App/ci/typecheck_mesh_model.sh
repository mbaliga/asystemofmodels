#!/bin/bash
# Builds and runs the pure requester logic (iOS/MeshModel.swift) and its unit tests (Tests/iOSOnly/MeshModelTests.swift) on Linux, against the portable AsomMesh
# products (AsomMeshCore, AsomMeshClient). Evidence level E0. It proves the logic compiles and behaves; it proves nothing about SwiftUI, UIKit, AVFoundation or any simulator.
#   apple/App/ci/typecheck_mesh_model.sh            (needs a Swift 6.1 toolchain on PATH)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mesh="$(cd "$here/../AsomMesh" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/Sources/MeshModelUnderTest" "$work/Tests/MeshModelUnderTestTests"
ln -s "$here/iOS/MeshModel.swift" "$work/Sources/MeshModelUnderTest/MeshModel.swift"
ln -s "$here/Tests/iOSOnly/MeshModelTests.swift" "$work/Tests/MeshModelUnderTestTests/MeshModelTests.swift"
cat > "$work/Package.swift" <<PKG
// swift-tools-version:6.0
import PackageDescription
let package = Package(
    name: "MeshModelUnderTest",
    platforms: [.macOS(.v14)],
    dependencies: [.package(path: "$mesh")],
    targets: [
        .target(name: "MeshModelUnderTest",
                dependencies: [.product(name: "AsomMeshCore", package: "AsomMesh"), .product(name: "AsomMeshClient", package: "AsomMesh")],
                swiftSettings: [.swiftLanguageMode(.v5)]),
        .testTarget(name: "MeshModelUnderTestTests",
                    dependencies: ["MeshModelUnderTest", .product(name: "AsomMeshCore", package: "AsomMesh"), .product(name: "AsomMeshClient", package: "AsomMesh")],
                    swiftSettings: [.swiftLanguageMode(.v5)]),
    ]
)
PKG
swift test --package-path "$work" 2>&1 | tee "$work/test.log" | tail -40
grep -E "Executed [0-9]+ tests, with 0 failures" "$work/test.log" | tail -1
