# APPLE: s3-apple-app (the iPhone and iPad requester UI)

`apple/App` now carries the requester screens of the mesh for iPhone and iPad, over the Swift requester lane `apple/AsomMesh` (`docs/s3/APPLE_MESH.md`). **Requester only.** This
device never lends, never listens, never browses, holds no key for anyone else, and sends no status to a peer. There is **no Apple Watch relay and no WatchConnectivity**:
OD-S3-12 defers it, because `WCSession` may route through Apple's servers when the phone and watch are not directly connected, and the public API cannot tell; that would be an
unledgerable egress. The watch keeps its S2 behaviour (watch-only, no mesh role) and its screens are unchanged.

**CI status: CI not yet run.** `.github/workflows/apple-mesh-app.yml` is written and parsed as YAML; no hosted run has happened. Everything under Verification ran on this builder
(Linux x86_64, Swift 6.1.2, JDK 21). No macOS, Xcode, simulator or device was available. Every Apple-only item below is **CI-ONLY** (compiled and run, if at all, by the hosted
macOS job) and **unverified here**: none of the SwiftUI, UIKit, AVFoundation or XCUITest code has been type-checked where it was written (only syntax-parsed with `swiftc -parse`).
Nothing is signed and nothing is device evidence: artefacts are `-UNSIGNED-not-for-release`, simulator results are E3 SIMULATOR, the device build is E1.

## What was built

| Path | What it is |
|---|---|
| `apple/App/iOS/MeshModel.swift` | The pure logic: the Amendment 3 copy and the borrow, status and manifest box text, the provider state words and glyphs, the pairing preview (`QrUri.parse`, nothing dialled), the error and failover wording, the SSE/JSON answer accumulator, the request body, the ledger line. Imports only portable AsomMesh products. |
| `apple/App/iOS/MeshController.swift` | The one `@MainActor` owner: the master switch (off by default, consent first), the lazily built `MeshClient` (`AppleMesh.makeClient`), pairing as S, the ordered provider list, Try over the mesh, the mesh ledger. Foreground flag from the app's active state; `callerPkg` is `self-ui:ios`. |
| `apple/App/iOS/MeshViews.swift` | `MeshDevicesView`, `MeshTryPanel`, `MeshLedgerSection`, `MeshStatusLine`, the consent sheet, the capture blur. |
| `apple/App/iOS/QrScanner.swift` | The camera sheet (AVFoundation, `.qr` only). |
| `apple/App/Shared/Screens.swift`, `ModelScreens.swift` | Four `#if os(iOS)` hooks (Devices, the Try panel, the Ledger section, the Status line). The watch target compiles `Shared/` too and sees none of it. |
| `apple/App/project.yml` | `AsomMesh` as a local package; `AsomMeshCore`, `AsomMeshClient`, `AsomMeshTransport` linked into `AsomMobile`; `NSCameraUsageDescription` and `NSLocalNetworkUsageDescription`; no `NSBonjourServices`. |
| `apple/AsomMesh/.../MeshClient.swift` | Three small additions found while building the manual-endpoint and borrow-switch UI (see Errata 1): `addEndpoint`, `endpointList`, `setRouting`. Tests added. |
| `apple/App/UITests/MeshE2EUITests.swift`, `Tests/iOSOnly/MeshModelTests.swift` | The simulator scenario and the unit tests of the pure logic. |
| `apple/App/ci/` | `mesh_bridge.py` (host side of the scenario), `lender/` (the en0 launcher), `run_sim_e2e.sh`, `check_mesh_app.py` (source guard), `evidence_mesh.py`, `typecheck_mesh_model.sh`, `test_mesh_bridge.py` (Linux dry run). |
| `.github/workflows/apple-mesh-app.yml` | The jobs below. |

## The UI

All colours, fonts and spacing come from `HyleSeam`. Red and green carry nothing: every state is a glyph and a word (ready = filled circle, cooling down = diamond, borrow off =
open square, paused = triangle, revoked = crossed square), and the provenance badge keeps circle, diamond, square with their labels.

- **Devices.** The master switch **Use my devices**, off by default. With it off the screen shows the switch, the Amendment 3 copy (the iPhone and iPad form of the owner-facing text,
  `MeshCopy.amendment3`) and the badge legend, and nothing else; no key, directory or file exists. Turning it on opens the consent sheet (the copy again, and the Local Network note);
  only "I understand, turn on" creates the identity key and the ledger. Then: **Pair a device**: Scan (camera) or paste or type the link; the app previews **"Connect to <name>?"**
  with the addresses it would use (name always labelled "(self-reported)", nothing dialled yet); on Connect it dials (foreground only) and shows the **six digit code**, blurred
  while the screen is captured, recorded or the app is inactive. The person reads the code out on the other device and taps Approve here only when that device accepted it (the
  other device types, this one never types). A wrong code on the other device ends the ceremony and nothing is paired. **Your devices, in the order they are asked**: per device the
  name, state, alias, Move up and Move down (the owner's order, kept across launches), the **borrow box** (a switch plus what borrowing means: never split, never moved once an
  answer has started), the **status box** (this device sends no status and asks for none), the known addresses, **manual endpoint entry** (same destination test as every other
  source: own-network addresses only, never public, never a name), Revoke (confirmed) and, once revoked, Forget. The **manifest box** is read-only: capability lists are not requested
  by this build, so there is nothing to approve (MANIFEST is "NOT BUILT" in `APPLE_MESH.md`).
- **Try.** Under the local Try: **Use my devices**, the same prompt sent to the first ready device of the list, the model id the device lends (default `stories15m`, a text field), a
  stream switch. The result shows the peer badge, `Served by peer:<alias>/<model>`, the egress and attempt count, the **failover line with its reason** (`peer-unavailable` or
  `peer-lost`, in words), and the request fields that were not sent. A request with no ready device fails with words, never silently.
- **Ledger.** Under the local ledger, the mesh ledger: every dial, session and attempt row, newest first, with the full attempt id (the join key with the lender's own ledger).
- **Status.** A `requester only` line with the switch state and the number of paired devices.

## Limits (stated, not hidden)

1. **Simulator networking.** The simulator is a process on the macOS host. The lender nodes listen on the runner's own `en0` RFC 1918 address and the app dials that address with the
   production address policy, so no loopback path exists in the app. Whether Network.framework reports the same-host connection as a LAN path (the dialer maps `.wifi` and
   `.wiredEthernet` to LAN, `.loopback` only for the test factory) is **unknown until the first hosted run**: a connection to a local address may be routed over `lo0`. If it is, the
   pairing step fails with `local-network-denied` in the app and the e2e job fails; the fix is in `apple/AsomMesh` (`NetworkPeerDialer`), not a loopback allowance in the app. If `en0` is
   not RFC 1918 the job is `BLOCKED(runner network)` with the address recorded.
2. **Local Network prompt, camera, Secure Enclave, real Wi-Fi: NEEDS-DEVICE-VALIDATION (OD-2).** The simulator shows no Local Network prompt, has no camera, and keeps the identity key in
   the Keychain (the Secure Enclave fallback of `AppleNik`). Pasting a link is the simulator path; the scan sheet is compiled only. Every Apple device row stays open until the owner supplies an Apple Team ID.
3. **OD-2.** Nothing is signed. Installing on the owner's iPhone or iPad needs a signing identity the repository does not have.
4. **Watch relay deferred (OD-S3-12).** No WatchConnectivity, no `WCSession`, anywhere in `apple/App` or `apple/AsomMesh` (a guard job enforces it; `apple-models.yml`'s own guard keeps passing).
5. **Foreground only.** The client refuses to dial unless the app is active, and nothing in the app starts a connection by itself. A stream that is in flight when the app is backgrounded is not continued.
6. **The lenders in CI are desktop nodes, not Apple devices.** What the simulator test shows is the app against real nodes of the desktop lane (llama.cpp `stories15m`), not against an iPad lender (there is none: OD-S3-3).
7. **Selected lender engine.** CI builds llama.cpp from `engine/llama.lock` for macOS and serves `stories15m` from it; it is a 15M-parameter story model, so the answer text is not meaningful, only that it is the peer's.

## Errata (found while building; nothing under `core/`, `desktop/`, `lab/`, or any `ERRATA.md` was edited)

1. `apple/AsomMesh` had no public way to add an endpoint, list endpoints or switch routing for one peer, which the brief's manual endpoint entry and borrow box need. `MeshClient` gained
   `addEndpoint(_:hostPort:)` (same `DestinationEligibility` test, source `user`), `endpointList(_:)` and `setRouting(_:enabled:)`, with two tests (`MeshClientTests`, 112 tests on Linux, 0 failures). No other file of the package changed.
2. `NodeTestLauncher` (desktop testkit) is loopback-only (`StaticInterfaces(listOf(NodeKit.loopbackIface()))`), so it cannot be bound to `en0`, which the brief asks for. It is not edited.
   `apple/App/ci/lender/En0Launcher.kt` is a copy of its body with the interface list replaced by one `en0` interface at the runner's private IPv4 address (it refuses a non-private address, exit 3),
   compiled in CI against the testkit jars (a separate Gradle build; nothing is added to `desktop/`). Same `NodeMain` wiring, same trust gate, same console. On macOS it injects the file key tier as `MacTestLauncher` does.
3. The `ProviderOrder` of `apple/AsomMesh` is in memory only. The app keeps the owner's order in `UserDefaults` (the pin ids, no secret) and re-applies it after `loadProviders()`.
4. `apple/App/project.yml` still has the S1 watch-only note; its mention of the companion relation was reworded to say the relation is deferred (the guard bans the word it used).
5. `apple-app.yml` and `apple-models.yml` (unedited) now build a project that links `AsomMesh`, whose `AsomMeshTransport` and `AsomMeshIdentity` have so far only been compiled for macOS (`apple-mesh.yml` has no iOS build).
   Their first run with this change is part of this package's acceptance. `apple-app.yml` does not copy `Package.resolved`, so there `swift-crypto` resolves anywhere in its `3.15.1 ..< 5.0.0` range; this workflow copies the pinned file.
6. The S2 `ScreenTourUITests` row for Devices asserted the S1 placeholder text; it now asserts the new line (`Use my devices lets this device borrow your other devices`), which `MeshDevicesView` (iOS only) shows itself; the shared `AppScreen.devices.marker` keeps its S2 text, so the watch's Devices screen is unchanged and makes no claim of borrowing. The badge-legend assertions on Devices are unchanged and still hold with the switch off.

## Verification

Run on this builder (Linux x86_64, Swift 6.1.2, JDK 21, Gradle through the Maven mirror). Nothing ran on macOS, in a simulator or on a device.

### `swift test --package-path apple/AsomMesh` (the package gained two tests)

```
Executed 112 tests, with 1 test skipped and 0 failures      (the skipped one is TestkitIntegrationTests: it needs macOS and the JVM testkit)
MeshClientTests: Executed 17 tests, with 0 failures          (was 15)
```

### `apple/App/ci/typecheck_mesh_model.sh` (the pure logic of the app and its unit tests, compiled against AsomMeshCore and AsomMeshClient, Swift 5 language mode)

```
Test Suite 'MeshModelTests' passed
	 Executed 9 tests, with 0 failures (0 unexpected)
```

### `apple/App/ci/test_mesh_bridge.py` (the host side of the simulator scenario, a third real node standing in for the app; two real nodes listening on 10.77.0.2, not on loopback)

```
ok   wrong code refused, nothing paired (both sides)
ok   two lenders paired two-sided
ok   3 borrows served by lenders, failover after the kill; attempt ids 3
join: {'attempts': 3, 'joined': 3, 'missing': [], 'lenderServedRows': 3, 'exports': ['A', 'B']}
ok   every borrowed attempt id is an infer-served row in a lender's own ledger
PASS test_mesh_bridge
```
LAB evidence: it proves the bridge, the launcher and the join. `10.77.0.2` is a private address added to the loopback device (this builder's own address is not RFC 1918). The nodes ran as an unprivileged
uid (`setpriv`) because a node refuses root, with the scripted lender engine (`--lender`), not llama.cpp; the macOS job uses llama.cpp `stories15m`.

### Guards

```
check_mesh_app: ok (no WatchConnectivity/WCSession, no listener or browser, no CloudKit/App Attest/telemetry, no loopback path, plist keys, caller package, blur)
check_mesh_app --selftest: selftest ok       (a planted violation of each rule M1..M7 is caught; apple/App/ci is skipped)
check_apple_hyle: ok                         (the S1/S2 colour and networking guard, unchanged, still passes on the new sources)
check_hyle: OK (6 fragment(s))
apple/AsomMesh/ci/guards.sh                  all 11 "guard ok"
```
`swiftc -parse` accepted `MeshController.swift`, `MeshViews.swift`, `QrScanner.swift`, `MeshModel.swift`, `MeshE2EUITests.swift` and the edited `Screens.swift` and `ModelScreens.swift` (syntax only).

### Not run (stated, not claimed)

Everything on macOS: `xcodegen generate`, the resolution of the three AsomMesh packages by Xcode, every `xcodebuild` (the app, the unit tests, the unsigned generic iOS device build, the UI tests), any simulator,
the `en0` address check, llama.cpp and the Swift helper builds on macOS, `run_sim_e2e.sh`, `MeshE2EUITests` (paste-URI pairing, SAS approve, a wrong code refused, streamed and non-streamed borrow, failover when the
first lender is killed, revoke refused, the two-sided join on `attemptId`, the screenshots), the `apple-mesh-app.yml` jobs on a hosted runner (the file was parsed as YAML and its pins checked, nothing more), and every Apple
device item (camera, Secure Enclave, the Local Network prompt, real Wi-Fi) which stays NEEDS-DEVICE-VALIDATION.
Also not run: the Linux jobs of `apple-mesh-app.yml` as a workflow (their commands were run by hand, with the differences stated above).

## Acceptance, as of this commit

1. Simulator suites pass, or BLOCKED with a URL: **not yet run** (CI-ONLY). No URL exists yet.
2. Pairing (including a mismatch), borrow, failover and revoke with joins: written and, for the host side, exercised on Linux against two real nodes; the app side is **unverified**.
3. Unsigned device build: written (`device-build` job), **not run**.
4. S1/S2 Apple workflows green unedited, including the `apple-models` guard: the guard commands pass here; the Xcode builds of `apple-app.yml` with `AsomMesh` linked are **not run** (Errata 5).

## Same-host routing (e2e) and the lender's models path

- The simulator app dials the runner's own en0 address. macOS routes that over lo0, so Network.framework reports `.loopback`. `NetworkPeerDialer` reads such a path as LAN only when `SameHostRouting.loopbackPathIsLan` holds: the destination passes `DestinationEligibility` (overlay not selected) and is an address of one of this host's own up, non-loopback interfaces (`getifaddrs`). 127/8, `::1`, public, wildcard and 100.64/10 stay refused; the pure rule is unit-tested in `LedgerAndPolicyTests`. UNVERIFIED until a hosted macOS run; the owner may reject this relaxation, in which case the e2e is `BLOCKED(same-host routing)`.
- With `--host mac` the bridge copies stories15m to `$HOME/Library/Application Support/xyz.mdhv.asom-dev/models` (MacMode.DEV), the XDG path otherwise, and fails before `ready.json` if the file is missing or `mesh status` does not report `engine` true.
