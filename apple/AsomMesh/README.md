# apple/AsomMesh: the Swift requester lane of asom-mesh/1 (S3, s3-apple-mesh)

Requester only: no listener, no lending, no discovery. UNSIGNED, not for release, NOT DEVICE EVIDENCE. The design, the deviations and the verification record are in
[`docs/s3/APPLE_MESH.md`](../../docs/s3/APPLE_MESH.md).

```sh
export PATH=/opt/swift/swift-6.1.2-RELEASE-ubuntu24.04/usr/bin:$PATH     # this container; elsewhere a Swift 6.1 toolchain
swift test --package-path apple/AsomMesh                                  # Linux: 105 tests and the lab families; macOS adds the testkit integration (CI only)
swift run --package-path apple/AsomMesh asom-mesh-lines check W04,W05,W06,W10,L02
swift run --package-path apple/AsomMesh asom-mesh-lines lines W04,W05,W06,L02 > swift.lines 2> swift.notimpl
./gradlew -p lab :conformance-runner:run --args='lines W04,W05,W06,L02' --quiet > jvm.lines
python3 apple/ci/lane_diff.py jvm.lines swift.lines --known apple/AsomMesh/ci/known-disagreements.txt --not-implemented apple/AsomMesh/ci/not-implemented.txt
apple/AsomMesh/ci/guards.sh                                               # source guards
```

Targets: `AsomMeshCore` (portable), `AsomMeshClient` (portable `MeshClient`), `AsomMeshTransport` and `AsomMeshIdentity` (Apple only, empty on Linux),
`AsomMeshConformance` and `asom-mesh-lines` (the lab vector runner). `ci/not-implemented.txt` lists every vector the JVM lane prints and this lane does not, with its reason.
