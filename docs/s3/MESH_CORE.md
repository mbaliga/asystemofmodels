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
| `:core:mesh` | `xyz.mdhv.asom.mesh` | contract, manifest | `wire`, `pairing`, `trust`, `tls`, `transport`, `session`, `policy`, `ledger`, `integration` promoted from `lab/mesh-proto`, `lab/mesh-policy`, `lab/ledger-model`; new: `identity`, `net`, `transport` (listener, dialer), `trust.FileRegistryStore`, `ledger.MeshLedgerSink`, `node` (`MeshNode` facade, `PeerExecutor`, `StatePublisher`, the pairing coordinator, `QuiescenceGate`, ports). `testFixtures`: `testkit` (`TestOnlySentinel`, `FrameTap`, `TestLenderMain`, `W08ServerMain`, in-memory ports, `NodeKit`), the HostileKit/RecordTap/RawHello/HonestKit (package `mesh.tls`, moved here from `src/test` so that `W08ServerMain` can use them), the W04/W05 vector evaluators |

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
| `DialRows` | `mesh.transport` | supplied by the node (the facade writes its DIAL rows through the session node, which owns the session id) |
| `SituationProbe { view(): LenderLocalView }` | `mesh.node` | `FixedSituation` (testkit); platforms supply the real sampler |
| `LenderEngine` (= `EnginePort`), `LenderPolicy` (= `LenderPolicyPort`) | `mesh.node` aliases of `mesh.session` | `NoopEngine`, `ScriptedEngine` (testkit, deterministic) |
| `TlsContextFactory { dial; accept }` | `mesh.node` | `TlsContextFactory.JSSE` (the T2 profile over `MeshTls`) |
| `Clock { nowMs() }` | `mesh.node` | `Clock.SYSTEM`, `ManualClock` (testkit) |
| `MeshConfig(port, advertise, pairingGrants, tickMs, ...)` | `mesh.node` | default port 11436; `pairingGrants` default `{state}` (PROVISIONAL) |
| `ClaimInputs { inputs(): ManifestClaim? }` | `mesh.node` | supplied by the platform; with `ManifestApprovals` it gates manifest serving |
| `EndpointStore` | `mesh.trust` | `FileRegistryStore`, `MemoryEndpointStore` |
| `BenchSource` | `mesh.manifest` seam | `S2VerifyBenchSource` |
| TLS (T2 profile) | `mesh.tls` | `MeshTls` (TLS 1.3 only, mutual, `verifyPeerChain` the only trust path, fresh `SSLContext` per connection, ALPN checked after the handshake, no SNI, no resumption, no 0-RTT) |

## Built, and not built

Built and tested here: A (contract), B (manifest seam, M10), the promoted wire/trust/pairing/TLS/session/policy/ledger code, `identity` (NIK file store with
passphrase wrap, `LeafIssuer`, memory-only leaf), `net` (interfaces, confirmations, eligible addresses, destination eligibility, W09/W10), `MeshListener` and
`MeshDialer` with their gates, `FileRegistryStore`, `MeshLedgerSink` + adapter, D (root wiring, catalog entries, brief section 4 rows), E (docs, DECISIONS rows), F (workflow),
and, in the second pass (reviewer defects):

- **`node.MeshNode` facade** over the ports above: `enable()` and `disable()`, `confirmNetwork`, `openPairingWindow()` (D, a 120 s single-use window, QR text), `join(qr)` (S),
  `approve(typedSas?)` (on D the typed code is compared, three wrong codes end the ceremony), registry operations (`peers`, `pausePeer`, `restorePeer`, `revokePeer`, `forgetPeer`,
  `setInboundScopes`, `setRoute`), the `PeerExecutor` (offer, accept, body, stream, cancel; typed `PeerOutcome` with byte counts), the `StatePublisher` (a `LivePort`; band changes
  are local events), manifest request and serve (`ClaimInputs`, `ManifestApprovals`: served only with the `manifest` scope AND the owner's approval of the exact body digest), and endpoint
  learning (an endpoint announced in a verified HELLO or HELLO_ACK replaces the learned `hello`/`lastKnown` ones only after destination eligibility; `qr` and `user` stay; an announcement with
  nothing eligible changes nothing). Every dial (`sessionTo`) goes: reason token, destination eligibility for the endpoint's source, `authorizeOutbound`, the durable DIAL intent row, then the connect.
- **Quiescence by construction.** `MeshDialer.dial(reason, ...)` and `MeshDialer.preflight(reason, ...)` take the `ReasonToken` as a required input; null is refused (`NO_REASON`) before
  anything is checked, written or opened. The node has no timer that dials: its housekeeping tick (`tickMs`) only flushes the `INBOUND_REFUSED` count, samples the situation, refreshes the listener's
  view of the network and expires the pairing window.
- **Listener fixes.** `MeshListener(onRefused = ...)` is called for every connection closed before authentication (an ineligible remote address, or a connection that reached a just-closed
  listener); the node wires it to the `INBOUND_REFUSED` counter, so such closes reach the one counted row per window. The listener records the interface kind of every bound address
  (`NetworkConfirmations.Eligible.kindOf`) and judges both the bind and the remote address with `overlaySelected = (kind == OVERLAY)`: a 100.64.0.0/10 peer is refused on a WIFI or ETHERNET listener.
- **Dialer fix.** `MeshDialer.connect` closes the socket on every failure path (timeout, unreachable, ineligible local address, a throwing outcome row) and hands it over only on success.
- **Lender admission (S3_PLAN 4.2).** `LenderSituation.admitMaxWaitMs` and row 6b: `PEER_BUSY` when `estStartMs > min(offer deadline, admitMaxWaitMs)`. The class is read from the offer's deadline
  (at most 60 s: interactive, 15 000 ms; longer: batch, 120 000 ms; both PROVISIONAL, `NodeConfig.admitMaxWaitInteractiveMs/BatchMs`). The default of a bare `LenderSituation` stays the lab behaviour
  (no bound), so the lab conformance families are unchanged. `estStartMs` is kept in `LenderDecision` and written into `routeDetail` (`estStartMs=N`) of the lender's own decline row; it is NOT put on the
  wire, because the frozen `INFER_DECLINE` has no such member and LP-1 forbids a wire value that moves with the lender's own load (see Errata 4).
- **Testkit** (`testFixtures`, package `mesh.testkit`; shipped only in `mesh-testkit-UNSIGNED-not-for-release.zip`, with `bin/test-lender.sh` and `bin/w08-server.sh`): `FrameTap` (decrypted-frame JSONL,
  active only under the sentinel AND `-Dasom.mesh.testLoopback=true`, otherwise `wrap` returns the connection untouched), `TestLenderMain` (options `--port --advertise --decode-tps --ttft-ms
  --fail-after-tokens --sas --sas-stdin --role requester --join --approve --requests`, file NIK, file registry, JSONL ledger; refuses to start without the flag), `W08ServerMain`/`W08Server`
  (W08 against a real `MeshNode`, in the lender role with a hostile TLS client and in the requester role with a hostile TLS server), `NodeKit` and in-memory ports.

**NOT built in this package (stated plainly; each is listed as not run, not claimed):**
- The T16 allow-list normaliser was not changed from the promoted lab code.
- Property tests specific to the registry on `FileRegistryStore` (the lab's property tests run on `InMemoryPeerStore`).
- `MeshRowWriter` as a separate class: the row discipline is the promoted lab `NodeLedger` / `SessionRows` / `FrameRows` (all design 8.4 row kinds, no LOCATE), adapted by `ContractRowSink`.
- The facade has no `LOCATE`/mDNS (OD-S3-3), no routing (s3-mesh-router) and no platform code. `JvmInterfaceProvider` is Linux only; macOS and Windows supply their own `InterfaceProvider` later.
- The facade does not persist `NetworkConfirmations`: the platform keeps them and passes them in.

## Deviations (S3_PLAN section 8.3, as they apply here)

- **D-S3-1** Equality with the lab is proved by passing the same `lab/conformance` vectors in place (read from `lab/conformance`, never copied): see the family lines below.
- **D-S3-6** Test-only loopback exists only in JVM testkits: `LoopbackPolicy.allowed()` needs the class `xyz.mdhv.asom.mesh.testkit.TestOnlySentinel` to be loadable (it lives in
  `testFixtures`) AND `-Dasom.mesh.testLoopback=true`. `shippedJarHasNoTestkit` proves the main jar has no `testkit`, `FrameTap` or sentinel entry.
- **D-S3-7** Manifests before S4 carry an S2-verify block or no results. `S2VerifyBenchSource` returns null with a stated reason when no S2 verify run produced a bench document;
  the composer then refuses to sign (`ManifestUnavailable`), because the schema requires a `bench` member. It never invents numbers.
- **D-S3-10** The leaf key is memory-only on desktops: `MemoryLeafStore` never writes; `IdentityTest` watches the working tree for file-system events while leaves are issued and
  re-issued and greps every file for the leaf private key bytes.
- **D-S3-11** Testkit options (`--advertise`, `--sas`, `--sas-stdin`, `--port`, `--decode-tps`, `--ttft-ms`, `--fail-after-tokens`, `--role requester`) are built in `TestLenderMain`. `--sas`/`--sas-stdin` make D compare the typed code (a wrong code is refused); without them D auto-approves and prints the SAS using the test-only `MeshNode.testOnlyExpectedSas()`, which answers only under the sentinel and the flag.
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

4. `INFER_DECLINE` carries `retryAfterMs` only (frozen wire, `MessageCodecTest` and LP-1 pin that there is no `estStartMs` member), so S3_PLAN 4.2's "PEER_BUSY with `estStartMs`" is met
   on the lender's own row and decision object, not on the wire. If the router needs the estimate on the wire it needs an owner-signed additive field.
5. `MeshNode.enable()` does not create the NIK: "generated at first mesh enable only" is the platform's act (`FileNikStore.openOrCreate` is called by the host, and `TestLenderMain` does it),
   because the facade takes the `NikSigner` as a constructor port.

## Verification

All output below was produced on this builder (Linux x86_64, JDK 21 from the image, Gradle 8.14.3, `ANDROID_HOME` and `ANDROID_SDK_ROOT` unset for `jvmTest`). Nothing here ran on hosted CI
(JDK 17, windows-2025 and macOS were not available here).

### Bare-JDK `jvmTest`

```
core/contract          tests=29 skipped=0 failures=0
core/catalogue         tests=49 skipped=0 failures=0
core/routing           tests=59 skipped=0 failures=0
core/inference-api     tests=9 skipped=0 failures=0
core/manifest          tests=142 skipped=0 failures=0
core/mesh              tests=580 skipped=0 failures=0
server                 tests=79 skipped=0 failures=0
jvmTest total: 947 tests, 0 failures
```
(The root baseline before S3 was 211 tests in contract, catalogue, routing, inference-api and server; those five modules still total 225.)

### Per-family and per-check lines (`python3 core/mesh/tools/family_lines.py --require-all`)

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
PASS: W08 live against the node facade, both roles (W08ServerMain): 4 tests, 0 failures, 0 skipped
PASS: quiescence (real node, timers running, 0 dials and 0 frames over 60 simulated s without a reason): 1 tests, 0 failures, 0 skipped
PASS: MeshNode facade (pairing with typed SAS, executor, endpoints, manifest approval): 5 tests, 0 failures, 0 skipped
PASS: TestLenderMain as real processes: 3 tests, 0 failures, 0 skipped
PASS: lender admission S3_PLAN 4.2: 3 tests, 0 failures, 0 skipped
PASS: leaf never written to disk, FileNikStore permissions/symlinks/passphrase: 5 tests, 0 failures, 0 skipped
PASS: FileRegistryStore + registry: 27 tests, 0 failures, 0 skipped
PASS: listener/dialer eligibility on real sockets: 10 tests, 0 failures, 0 skipped
PASS: source laws (no android.*, no locate code, no telemetry dependency): 3 tests, 0 failures, 0 skipped
PASS: lab families through the promoted modules: 1 tests, 0 failures, 0 skipped
total: 751 tests, 0 failures
```

### W08 against `W08ServerMain` (both roles, JDK 21, loopback)

```
W08-server: roles=[lender, requester]; cases=35; accepted bad chains=0; honest ClientHellos=16 with pre_shared_key=0; hostile pre_shared_key seen=2, early_data seen=1; counted INBOUND_REFUSED rows=16; DIAL intent+outcome pairs=13; refusals={ALPN_MISMATCH=1, ALPN_MISSING=1, PEER_CERTIFICATE_MISSING=3, PEER_CHAIN_REJECTED=10, PROTOCOL_VERSION=1, not-tls=1, pin-mismatch=8, refused=4}
W08-server: PASS
```
(Also run from the unzipped `mesh-testkit-UNSIGNED-not-for-release.zip` with `bin/w08-server.sh --role lender`: 18 cases, PASS. JDK 17 was not available here.)

### Reviewer-defect checks

- Quiescence: `QuiescenceTest` builds the REAL node (paired peer, routing on, an endpoint on file), runs 60 simulated seconds of ticks (a manual clock, plus the node's own housekeeping thread at 1 ms) with
  situation band changes and an open pairing window, and asserts: gate admitted 0, 0 TCP connections reached the peer address, 0 DIAL/CONTROL/SESSION/PAIRING rows. Then `sessionTo(peer, null)` and `MeshDialer.dial(null, ...)`
  return `NO_REASON` and write nothing; with `LOCAL_CALLER_REQUEST` the same node dials, writes the DIAL rows and the peer sees a connection.
- Refused inbound: `ListenerDialerTest` counts a pre-authentication close through `onRefused`; the W08 lender cases each end in a counted `INBOUND_REFUSED` row (`refused:1`).
- Socket leak: 40 failed dials leave fewer than 10 descriptors open (`/proc/self/fd`), and write 40 `unreachable` outcome rows.
- Overlay range: `remoteEligible("100.64.1.2", kind)` is false for WIFI, ETHERNET and unknown, true for OVERLAY; `bind("100.64.0.9", WIFI)` is `NOT_ELIGIBLE`.

### Other runs

```
shippedJarHasNoTestkit: mesh.jar has 698 entries, 0 testkit/FrameTap/sentinel
testkitDist: mesh-testkit-UNSIGNED-not-for-release.zip (UNSIGNED, not for release); contains lib/mesh-test-fixtures.jar, bin/test-lender.sh, bin/w08-server.sh
python3 core/mesh/tools/s3_evidence.py --selftest   ->   s3 evidence selftest OK
lab/tools/isolation.sh  ->  check 4 FAILS until the integrator's re-pin R1 (core/, settings, build files and gradle/ changed); expected, not worked around
```

Catalog resolution (a scratch Gradle project using this repo's `libs.versions.toml`; recorded in the first pass): zxing `com.google.zxing:core:3.5.4` and CameraX `1.5.3` (core, camera2, lifecycle, view) resolved;
zxing 3.5.4 is over 14 days old; the CameraX AAR metadata says `minCompileSdk=35` and `minAndroidGradlePluginVersion=8.6.0`. No test library was added.

### Not run

Hosted CI (CI not yet run); JDK 17 (only JDK 21 here); windows-2025 and macOS permission behaviour (ACL path); an Android or Apple build; any device; the S3 multi-node jobs (docker fleet);
the PROPOSED W00-101; `MeshNode` over a non-loopback interface (loopback under the test policy is the only network used).
