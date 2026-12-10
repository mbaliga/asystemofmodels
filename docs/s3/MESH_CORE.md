# MESH_CORE: s3-mesh-core (wave 1)

Pure-JVM foundation of S3: the contract additions, `:core:manifest`, `:core:mesh`, catalog entries and the S3 decisions. It builds no routing (s3-mesh-router), no
platform code and no discovery: mDNS locate is not built (OD-S3-3), and there is no `locSeed`, `locKey`, `MdnsLite` or `LOCATE` anywhere (a source test pins it).

**CI status: CI not yet run.** `.github/workflows/s3-mesh-core.yml` is written and parsed as YAML locally; the hosted runs (JDK 17/21, windows-2025, macos-26 with the
macos-15-intel fallback) have not happened. Everything under Verification below ran on this builder's Linux x86_64 JDK, with Gradle 8.14.3.

**Isolation.** Edits to `core/`, `settings.gradle.kts`, `build.gradle.kts` and `gradle/` make `lab/tools/isolation.sh` check 4 (lab/desktop/UT isolation against the pinned
base) FAIL until the integrator's re-pin R1. That is expected and is not worked around; see Verification.

## Module map

| Module | Package | Depends on | Contents |
|---|---|---|---|
| `:core:contract` | `xyz.mdhv.asom.contract` | none | S3 additions (see CONTRACT_S3.md) |
| `:core:manifest` | `xyz.mdhv.asom.manifest` (`.json`, `.bench`) | none | strict JSON, JCS, base64, DSSE/ES256, `asom.manifest/1` codec, verifier, signer, M04 derivation and the `asom.bench/1` types; the seam (`Seam.kt`): `NikSigner`, `ManifestComposer`, `BenchSource`, `S2VerifyBenchSource`, `PriorOrigin`, `DeclaredClassPriors`, `ManifestApprovals`. `testFixtures`: `TestOnlyKeys` (private scalars), `InMemoryNikSigner`, the bench executor/fake host/scenarios and `M04Vectors` (test-only) |
| `:core:mesh` | `xyz.mdhv.asom.mesh` | contract, manifest | `wire`, `pairing`, `trust`, `tls`, `transport`, `session`, `policy`, `ledger`, `integration` promoted from `lab/mesh-proto`, `lab/mesh-policy`, `lab/ledger-model`; new: `identity`, `net`, `transport` (listener, dialer), `trust.FileRegistryStore`, `ledger.MeshLedgerSink`, `node.QuiescenceGate`. `testFixtures`: `testkit.TestOnlySentinel`, the W04/W05 vector evaluators |

Promotion was a copy with a package rename (`xyz.mdhv.asom.lab.json` to `...manifest.json`, `lab.bench` to `...manifest.bench`, `lab.manifest` to `...manifest`, `lab.policy` to `...mesh.policy`,
`lab.ledger` to `...mesh.ledger`, `lab.proto.*` to `...mesh.*`). The lab modules are untouched and still build in `lab/`. Every r4.1 reading in the promoted code is kept.
The lab runner's checkers for W04..W07p, L01, L02, M01..M06 were copied into `core/mesh/src/test/.../conformance` so the families run against the promoted code.

## Ports

| Port | Where | Implementations in this package |
|---|---|---|
| `NikSigner { pin; spkiDer; keyStorage; signEs256Der }` | defined in `:core:manifest`, re-exported as `mesh.identity.NikSigner` | `FileNik` (T0 file), `InMemoryNikSigner` (testFixtures) |
| `LeafStore` | `mesh.identity` | `MemoryLeafStore` (default: memory only, never written). Android and Apple supply Keystore and Keychain stores later |
| `PeerStore` (registry store) | `mesh.trust` | `InMemoryPeerStore`, `FileRegistryStore` (atomic, 0600, symlink-refusing, corrupt means `Unreadable`) |
| `MeshLedgerSink { append(RouteRecord) }` | `mesh.ledger` | none here; `ContractRowSink` adapts the lab discipline onto it. `append` is synchronous and THROWS: swallowing violates invariant 3 |
| `InterfaceProvider { list(): Iface(id, name, kind, addresses, fingerprint) }` | `mesh.net` | `JvmInterfaceProvider` (Linux only: kind from `/sys/class/net/<n>/type`, `uevent` DEVTYPE and `wireless/`, never from the name; fingerprint from `/proc/net/route` and `/proc/net/arp`; non-Linux returns OTHER) |
| `DialRows` | `mesh.transport` | supplied by the node |
| `BenchSource` | `mesh.manifest` seam | `S2VerifyBenchSource` |
| TLS (T2 profile) | `mesh.tls` | `MeshTls` (TLS 1.3 only, mutual, `verifyPeerChain` the only trust path, fresh `SSLContext` per connection, ALPN checked after the handshake, no SNI, no resumption, no 0-RTT) |

## Built, and not built

Built and tested here: A (contract), B (manifest seam, M10), the promoted wire/trust/pairing/TLS/session/policy/ledger code, `identity` (NIK file store with
passphrase wrap, `LeafIssuer`, memory-only leaf), `net` (interfaces, confirmations, eligible addresses, destination eligibility, W09/W10), `MeshListener` and
`MeshDialer` with their gates, `FileRegistryStore`, `MeshLedgerSink` + adapter, `QuiescenceGate`, D (root wiring, catalog entries, brief section 4 rows), E (docs,
DECISIONS rows), F (workflow).

**NOT built in this package (stated plainly; each is listed as not run, not claimed):**
- `MeshNode` facade (`enable/disable`, `confirmNetwork`, `openPairingWindow`, `join`, `approve(typedSas?)`, `PeerExecutor`, the state publisher, manifest request/serve with
  a `ClaimInputs` callback, learned-endpoint replacement). The lab's `session.MeshNode` (promoted) and the pieces above exist; the facade that wires them behind the listed
  ports (`SituationProbe`, `LenderEngine`, `LenderPolicy`, `Clock`, `MeshConfig`) was not written.
- `TestLenderMain`, `W08ServerMain` and the `FrameTap` frame logger. `testkitDist` and `shippedJarHasNoTestkit` exist and run, but the dist contains no executable mains.
- The lender admission change of S3_PLAN 4.2 (`PEER_BUSY` with `estStartMs` when estStart > min(deadline, `lenderAdmitMaxWaitMs`)) was not added to the promoted lender; the promoted lender keeps its lab behaviour.
- The T16 allow-list normaliser was not changed from the promoted lab code.
- Property tests specific to the registry on `FileRegistryStore` (the lab's property tests run on `InMemoryPeerStore`).
- `MeshRowWriter` as a separate class: the row discipline is the promoted lab `NodeLedger` / `SessionRows` / `FrameRows` (all design 8.4 row kinds, no LOCATE), adapted by `ContractRowSink`.

## Deviations (S3_PLAN section 8.3, as they apply here)

- **D-S3-1** Equality with the lab is proved by passing the same `lab/conformance` vectors in place (read from `lab/conformance`, never copied): see the family lines below.
- **D-S3-6** Test-only loopback exists only in JVM testkits: `LoopbackPolicy.allowed()` needs the class `xyz.mdhv.asom.mesh.testkit.TestOnlySentinel` to be loadable (it lives in
  `testFixtures`) AND `-Dasom.mesh.testLoopback=true`. `shippedJarHasNoTestkit` proves the main jar has no `testkit`, `FrameTap` or sentinel entry.
- **D-S3-7** Manifests before S4 carry an S2-verify block or no results. `S2VerifyBenchSource` returns null with a stated reason when no S2 verify run produced a bench document;
  the composer then refuses to sign (`ManifestUnavailable`), because the schema requires a `bench` member. It never invents numbers.
- **D-S3-10** The leaf key is memory-only on desktops: `MemoryLeafStore` never writes; `IdentityTest` watches the working tree for file-system events while leaves are issued and
  re-issued and greps every file for the leaf private key bytes.
- **D-S3-11** Testkit options (`--advertise`, `--sas`, `--sas-stdin`, `--port`): not built here (no `TestLenderMain`); recorded in DECISIONS.
- Own deviation A: `LabRouteRecord` DIAL rows now accept `addrSource` `lastKnown` besides qr, hello, user (the registry endpoint sources of S3_PLAN section 0).
- Own deviation B: the promoted lab test `RecordProjectionTest` pinned the frozen four `Egress` members; it now pins five (S3 adds PEER) and `EgressMemberSetTest` pins the set.
- Own deviation C: `TestOnlyKeys` (private scalars) moved to `testFixtures`; main keeps only the public node ids in `TestOnlyNodeIds`, and a test fails if the two differ.
- Own deviation D: `ManifestSigner` keeps its lab public surface (`SignerSurfaceTest` pins it); the NIK path is an `internal` `signOwnWith` reached through `ManifestComposer`.
- Own deviation E: vectors M10, W09 and W10 are new, `oracle: self`, and live in `testFixtures/resources/conformance` (never in `lab/`). The W09 fingerprints were produced by a Python hashlib script, then compared by the Kotlin test.

## Lab vectors activated, and the PROPOSED cases

- W00, W01 normative: pass through `S3ContractTest`. W00-001/002 (exhaustive header set), W00-003 (error codes) and W00-004 (egress) are checked MODULO the exact S3 additions
  (`FAILOVER`, `LEDGER_UNAVAILABLE`, `peer`); the lab vector files are not edited.
- PROPOSED W00-100, W00-102, W00-103, W00-104: PASS against the contract (Served-By peer form, `MESH_STREAM_INTERRUPTED`, `peer-unavailable`, `peer-lost`).
- PROPOSED W00-101 (`owned_by: asom-peer` on `/v1/models`): NOT RUN here; it is a server case and belongs to s3-mesh-router.
- PROPOSED W01b-reach: PASS in its contract form (header `peer`; terminal row egress `peer`, `servedClass` `local`). The recorded W01b normative vectors need `:server` and are not run here.
- W04, W05, W06, W07, W07p, L01, L02, M01 to M06: activated through the promoted checkers (counts below). W08: the promoted live suites (`W08HandshakeTest` and the hostile-frame suites).
- New: M10, W09, W10.

## Errata

None filed against `lab/ERRATA.md` or `ERRATA.md` (never edited). Found while promoting:
1. `lab/conformance/wire/W00-constants.json` W00-003 and W00-004 describe the frozen v1 sets and so cannot be read unchanged by code that has the S3 additions; this package checks them modulo the additions.
2. The lab's own `isolation.sh` check 4 reports every promoted file as "not at base, present now" until R1.
3. `NikSigner.keyStorage` must be one of the manifest schema's set (`strongbox`, `tee`, `secure-enclave`, `tpm`, `os-keystore`, `file`, `unknown`); `software` is refused (found by a failing round-trip test).

## Verification

All output below was produced on this builder (Linux x86_64, JDK from the image, Gradle 8.14.3, `ANDROID_HOME` unset for `jvmTest`). Nothing here ran on hosted CI.

### Bare-JDK `jvmTest` (ANDROID_HOME and ANDROID_SDK_ROOT unset)

```
core/contract tests 29 skipped 0 failures 0 errors 0
core/catalogue tests 49 skipped 0 failures 0 errors 0
core/routing tests 59 skipped 0 failures 0 errors 0
core/inference-api tests 9 skipped 0 failures 0 errors 0
core/manifest tests 142 skipped 0 failures 0 errors 0
core/mesh tests 558 skipped 0 failures 0 errors 0
server tests 79 skipped 0 failures 0 errors 0
TOTAL 925 failures 0 skipped 0
```
(The root baseline before S3 was 211 tests in contract, catalogue, routing, inference-api and server; those five modules now total 225.)

### Per-family and per-check lines (`python3 core/mesh/tools/family_lines.py`)

```
family W04: 444 vectors, 444 pass, 0 fail, 0 proposed-skipped, oracle: self=444
family W05: 185 vectors, 185 pass, 0 fail, 0 proposed-skipped, oracle: self=185
family W06: 284 vectors, 284 pass, 0 fail, 0 proposed-skipped, oracle: self=284
family W07: 114 vectors, 114 pass, 0 fail, 0 proposed-skipped, oracle: self=114
family W07p: 110 vectors, 110 pass, 0 fail, 0 proposed-skipped, oracle: self=110
family L01: 61 vectors, 61 pass, 0 fail, 0 proposed-skipped, oracle: self=61
family L02: 25 vectors, 25 pass, 0 fail, 0 proposed-skipped, oracle: self=25
family M01: 105 vectors, 105 pass, 0 fail, 0 proposed-skipped, oracle: self=105
family M02: 20 vectors, 20 pass, 0 fail, 0 proposed-skipped, oracle: self=20
family M03: 108 vectors, 108 pass, 0 fail, 0 proposed-skipped, oracle: self=108
family M04: 131 vectors, 131 pass, 0 fail, 0 proposed-skipped, oracle: self=131
family M05: 42 vectors, 42 pass, 0 fail, 0 proposed-skipped, oracle: self=42
family M06: 10 vectors, 10 pass, 0 fail, 0 proposed-skipped, oracle: self=10
PASS: EgressMemberSetTest: 1 tests, 0 failures, 0 skipped
PASS: RouteRecord goldens (default Json + desktop-sink Json), W00/W01/W01b in place: 11 tests, 0 failures, 0 skipped
PASS: M10 prior/source/approvals: 1 tests, 0 failures, 0 skipped
PASS: NikSigner round trip: 4 tests, 0 failures, 0 skipped
PASS: W09 + W10 (fingerprint, destination eligibility): 4 tests, 0 failures, 0 skipped
PASS: W08 live handshake (both roles): 40 tests, 0 failures, 0 skipped
PASS: L-L13..L-L19 and the real-TLS integration gate: 22 tests, 0 failures, 0 skipped
PASS: fail-closed FC-1..FC-5 (a sink throw stops all frames): 15 tests, 0 failures, 0 skipped
PASS: quiescence (0 dials over 60 simulated s without a reason): 1 tests, 0 failures, 0 skipped
PASS: leaf never written to disk, FileNikStore permissions/symlinks/passphrase: 5 tests, 0 failures, 0 skipped
PASS: FileRegistryStore + registry: 27 tests, 0 failures, 0 skipped
PASS: listener/dialer eligibility on real sockets: 6 tests, 0 failures, 0 skipped
PASS: source laws (no android.*, no locate code, no telemetry dependency): 3 tests, 0 failures, 0 skipped
PASS: lab families through the promoted modules: 1 tests, 0 failures, 0 skipped
total: 729 tests, 0 failures
```

### Other runs

```
shippedJarHasNoTestkit: mesh.jar has 659 entries, 0 testkit/FrameTap/sentinel
testkitDist: mesh-testkit-UNSIGNED-not-for-release.zip (UNSIGNED, not for release)
python3 core/mesh/tools/s3_evidence.py --selftest   ->   s3 evidence selftest OK
lab/tools/isolation.sh  ->  ... "core/manifest/...: not at base, present now" lines ..., law: OK, ISOLATION: FAILED   (check 4, expected until R1)
```

Catalog resolution (a scratch Gradle project using this repo's `libs.versions.toml` and the same repositories; `java-api` usage):
```
dependency com.google.zxing:core:3.5.4 -> com.google.zxing:core:3.5.4
dependency androidx.camera:camera-core:1.5.3 -> androidx.camera:camera-core:1.5.3
dependency androidx.camera:camera-camera2:1.5.3 -> androidx.camera:camera-camera2:1.5.3
dependency androidx.camera:camera-lifecycle:1.5.3 -> androidx.camera:camera-lifecycle:1.5.3
(camera-view:1.5.3 resolved as well)
```
zxing 3.5.4: released 2025-11-11 (maven-metadata `lastUpdated 20251111211538`), over 14 days before 2026-12-10. CameraX 1.5.3 (2026-01-29): the AAR metadata of all four artifacts says
`minCompileSdk=35` and `minAndroidGradlePluginVersion=8.6.0`, so it fits compileSdk 35 and AGP 8.7.3 (1.5.0 and later; 1.4.2 would have worked too). No test library was added.

### Not run

Hosted CI; windows-2025 and macOS permission behaviour (ACL path); an Android or Apple build; any device; the S3 multi-node jobs; the `MeshNode` facade tests; `TestLenderMain`/W08 server
mains; the PROPOSED W00-101.
