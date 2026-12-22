# S3 on Android: the phone and the watch as mesh members

Package `s3-android-wear`. The owner's Android phones become full mesh members (borrow, lend, pair), and Wear OS becomes a requester. Everything run by this builder
is E0 (JVM) or E2 (Robolectric, unit). The emulator cases are **E3 EMULATOR EVIDENCE, CI ONLY**: they are written, compile, and are packaged, but **have not been run
here** (no emulator in this environment). Camera, real Wi-Fi, StrongBox, screen-off lending and battery are **NEEDS-DEVICE-VALIDATION**. No row in this document is
device validation.

**CI status: CI not yet run.** `.github/workflows/android-mesh.yml` parses as YAML and passes `desktop/tools/check_workflows.py`; none of its hosted jobs has run.

**Isolation.** Edits to `settings.gradle.kts` (one `include(":mesh-android")` in the SDK block) and the new modules make `lab/tools/isolation.sh` check 4 fail until the
integrator adds `mesh-android` to PROTECTED (R3). Not touched: `PROGRESS.md`, `*_BASE_SHA`, `ROOT_TEST_BASELINE`, `ERRATA.md`, `CLAUDE.md`, `core/`, `server/`, `lab/`,
`desktop/`, `engine/`, the existing workflows. Errata are filed here, below.

No discovery (NsdManager locate is not built, OD-S3-3). No loopback listener and no test mode in any delivered APK.

## What was built

| Piece | Where | Notes |
|---|---|---|
| NIK | `mesh-android` `AndroidNikStore` | P-256 in the Android Keystore, generated at the FIRST enable only (MESH_CORE erratum 5): StrongBox when the device has it, else the TEE (`KeyInfo.securityLevel` read back, never assumed: `strongbox` / `tee` / `os-keystore`). Attestation challenge on generation; `attestationChain()` reads it. Wear passes `tryStrongBox = false` (TEE). |
| Leaf (T9) | `AndroidLeafStore` | The leaf private key is generated INSIDE the Keystore; the NIK signs the node and leaf certificates over its public key with the core `CertTemplates` (byte-identical to `LeafIssuer`). Unless "serve while locked" is on, the key is `setUnlockedDeviceRequired(true)`. Two aliases, one per mode; a mode change deletes the other. |
| TLS | `AndroidTlsContextFactory` | The core `MeshTls` (a FRESH `SSLContext` per connection, TLS 1.3 only, ALPN, the core trust manager). No TLS artifact in the APK: `SSLContext.getInstance("TLSv1.3")` is the platform Conscrypt (minSdk 29). `selfCheck()` reports the provider. |
| Interfaces | `AndroidInterfaceProvider`, `AndroidInterfaces` | WIFI and ETHERNET only; VPN only as OVERLAY when the owner selected it; CELLULAR never (dropped before the list). Fingerprint: the core `fp1` over `iface or gateway or DNS`, stated weak, PLUS the `Network` handle (see below). |
| Reconfirm | `NetworkChangeWatch` | Reads `NetworkConfirmations`; says why in words; the one-tap reconfirm is `MeshNode.confirmNetwork`, an owner act. |
| Situation | `AndroidSituationProbe` | Battery band, thermal band 0..2, governor (RUN / QUEUE / HOLD), banded for the wire; `fsm` is `SERVING` only while the Lend gate holds the listener open, else `OFF`. The exact percentage and presence stay local (LP-1). |
| Registry | `RoomRegistryStore` | `PeerStore` + `EndpointStore` on Room. An unreadable row is `Unreadable` (the registry denies), a failed write returns false. |
| Ledger sink | `RoomMeshLedgerSink` over `ledger.LedgerWriter` | Fail-closed: intent, control, frame, dial, session, pairing, manifest, revocation and every peer row THROW `LedgerWriteException`; only a plain cloud OUTCOME row degrades (flagged in Status). |
| Room migration | `ledger` `MIGRATION_1_2` | The 24 A9 columns (all nullable). Export includes the new keys only when non-null (CD-17), so a v1 row exports as before. `RecordMapping` maps all 24. |
| Lend gate | `LendGate`, `LendSettings` | When may the listener be open (below). |
| Snapshot | `MeshSnapshotSource` | Freezes SELF and the paired peers for ONE local request (the only moment it may dial, reason `LOCAL_CALLER_REQUEST`). |
| QR | `QrCodes` | zxing-core encode and decode. No ML Kit, no GMS. |
| App | `ServiceLocator.mesh` (`MeshController`) | Wires `MeshNode` + `MeshPipeline` (through `MeshRuntime` into `AsomServer`), the phone's BYOK keys as the cloud members, per-app "Use my devices" (default off), "Never use the cloud" (default off). |
| Screens | Devices, Lend, Status, Ledger, Try | Below. |
| Wear | `WearMesh`, `WearDevices` | Requester only. Below. |
| CI | `.github/workflows/android-mesh.yml`, `app/ci/apk_policy.sh`, `mesh-android/ci/*` | Below. |

### Devices screen (`DevicesScreen`)

- The master switch **Use my devices**, OFF by default. Turning it on shows the Amendment 3 copy first (`AMENDMENT_3_COPY`, the owner-facing form of IC-3 (i) to (vi)) and
  creates nothing until "I understand". With the switch off the screen shows the switch, the copy and the provenance legend, and nothing else.
- **Network**: each WIFI or ETHERNET interface with Confirm; a banner (and one local notification) when a changed `Network` paused sharing, with "Confirm again".
- **Pair**: Show code (D: the 120 s window, `FLAG_SECURE` while the QR is on screen, the countdown, a field for the typed six-digit code); Scan (CameraX + zxing, a separate
  `ScanActivity`) or Paste (the pairing text, always available without the camera) then the SAS shown on S.
- **T5 consent**, per peer, three SEPARATE boxes, each OFF for a new peer: "Send my apps' requests to this device" (`setRoute`), "Let this device use my compute"
  (inbound `infer`), "Let it see my status" (inbound `state`). The node is built with `pairingGrants = {}`, so a new row has no inbound scope.
- **Peers**: violet diamond and the word "peer" (`ProvenanceBadge`), the node tag, status, scopes; Suspend, Restore, Revoke, Forget; a manual endpoint field (judged by the
  core destination test: a public or cellular address is refused with its code); the manifest section, view-first (below).
- **Cloud members**: cyan square and the provider name for each provider that has a key in the existing vault. Keys are not shown and not transferred.
- **Apps**: per paired app, "devices" and "no cloud" switches (default off).
- **Advisor**: the switch is shown disabled with its reason: this phone has one engine handle, so a second instance does not fit the RAM guard (S3_PLAN 4.5). The deterministic
  router decides alone.
- **Mesh test burst**: six short non-stream requests to this phone's own `127.0.0.1:11435` under `X-Asom-Policy: auto` as the `device-owner` caller, with a tally of
  `X-Asom-Egress`, `X-Asom-Served-By` and `X-Asom-Failover`. It refuses with a sentence if the switch or the caller's toggle is off.

### Lend screen (`LendScreen`, PF mode)

Two ways to lend, both off by default:

- **Lend now** lasts while the Lend screen is the frontmost UI (PF mode, `lendScreenFront`); leaving the screen stops it.
- **Lend while charging** (opt-in, in the existing FGS, screen off) is possible only with **Serve while locked** ON and the T9 warning accepted (`LendGate.T9_TEXT` sits beside
  the switch); without both the switch is disabled and says why.

`LendGate.decide` gives a typed closed reason (`MESH_OFF`, `NO_CONFIRMED_NETWORK`, `RECONFIRM_NETWORK`, `NOT_LENDING`, `T9_NOT_ACCEPTED`, `NOT_CHARGING`) or an open one
(`pairing-window`, `lending`, `lending-while-charging`). A changed `Network` closes even a pairing window. The lender's engine is `LocalEngineLender` over the app's
`OccupancyEngine(engineSelection.engine)`: the same decorated engine serves the local daemon, the lender and the router's SELF queue term (`LlamaLocalEngine` does not override
`occupancy()`, and `engine/` is not owned here).

### Status, Ledger, Try

Status: "Use my devices", the peer listener (open on which address, or closed), lending (the gate's reason), the paired count, a warning line when sharing is paused. Ledger: a
peer row is a diamond and the word "peer" (never colour alone), and a mesh row shows its kind, phase, code, destination and failover; the export carries the S3 keys.
Try: "Send via my devices" sends the same request under `auto` and shows the egress, `Served-By` and `Failover` echo with the matching provenance badge.

### The watch (`WearMesh`)

Requester only. It never lends: its lender policy never serves, its engine port is the core `NoopEngine`, and it opens the listener only for the 120 s pairing window the owner
opened on the confirmed address (the D role), or while a paired device is allowed for borrowing. It holds no cloud key: the pipeline's cloud tier is empty and its cloud executor
refuses. The NIK is in the TEE. Rows go to Room, fail-closed. Devices: the switch (Amendment 3 short form, consent step), confirm a network, Show code with a digit pad for the six
digits typed from the other device's screen, the peers with their one T5 box ("Send my requests here") and Revoke. Try: "Send via my devices" runs `MeshPipeline` (SELF first,
then the allowed devices; never a cloud) as the caller `self-ui:wear` (see Errata E-A5). No camera: the watch only shows its code; the other device scans or pastes it.

## Permissions

| Permission or feature | App | Wear | Why |
|---|---|---|---|
| `CAMERA` + `uses-feature android.hardware.camera required="false"` | yes (the only addition to `:app`) | no | The pairing QR scan. Requested at the first tap on Scan, nowhere else. Paste always works. |
| `ACCESS_NETWORK_STATE` | declared in `mesh-android`'s manifest | same | Read-only `ConnectivityManager` (Network handle, transports, link properties). Already in the merged manifest through WorkManager; declared so the mesh does not depend on that. Not a user-visible permission. |
| Location, `NEARBY_WIFI_DEVICES`, `ACCESS_LOCAL_NETWORK`, a battery-optimisation exemption | none | none | targetSdk stays 35. `apk_policy.sh` rejects each. |
| Cellular | never | never | Dropped from the interface list; a connect whose local address is not a confirmed address is closed before TLS. |

The merged release manifests (measured): `:app` INTERNET, FOREGROUND_SERVICE, FOREGROUND_SERVICE_SPECIAL_USE, POST_NOTIFICATIONS, RECEIVE_BOOT_COMPLETED, **CAMERA**, ACCESS_NETWORK_STATE,
WAKE_LOCK and androidx's own `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`; `:wear` INTERNET, ACCESS_NETWORK_STATE, WAKE_LOCK, RECEIVE_BOOT_COMPLETED, FOREGROUND_SERVICE and the same androidx one.
New artifacts: `com.google.zxing:core` 3.5.4 and CameraX 1.5.3 (core, camera2, lifecycle, view) in `:app` only. The versions pre-added to `gradle/libs.versions.toml` resolved and built; the
file is unchanged by this package.

## T9: serve while locked

By default the mesh leaf key demands an unlocked device (`setUnlockedDeviceRequired(true)`): a locked phone cannot complete a TLS handshake, so it cannot lend and a process on it
cannot use the key without the owner. "Serve while locked" relaxes exactly that, with its warning shown next to the switch; "Lend while charging" is meaningless without it (a charging
phone is usually locked), so it needs both the switch and the acknowledgement. Changing the mode deletes the other alias, so a key made for one mode never serves under the other.
The residual limit (stated, not hidden): with the switch on, any process that runs as this app can ask the Keystore to sign while the screen is locked.

## Reconfirm on a Network change

The Android fingerprint `SHA-256(iface or gateway or DNS)` is weak (most consumer routers are 192.168.1.1), so the confirmation also binds the `Network` HANDLE. The handle (and the
DNS servers) are folded into the gateway slot of the core's `fp1` fingerprint, so a re-created `Network` (reconnect, roam, VPN restart) is a fingerprint change; the core then reports
CHANGED, closes every listener socket on its next refresh, and nothing is eligible until the owner taps Confirm again. "Lend while charging" pauses meanwhile; one local notification
says why ("Sharing with your devices is paused ... Confirm this network again"). An address change inside the same `Network` rebinds without a reconfirm. Confirmations are kept in
memory: a process restart asks again (stricter than the design needs). Unit tests: `NetworkTest` (the JVM half of case 7).

## Quiescence and the listener

The node is built disabled. `MeshController.reevaluate()` (the FGS calls it every 5 s; screens call it on an action) is local state only: it enables the node when the Lend gate is
open, a pairing window is open, or at least one app has "Use my devices" on (borrowing armed), AND a network is confirmed and unchanged; otherwise it disables it. It never dials. Every dial
needs a reason token in the core (`MeshDialer.preflight`), and the snapshot that may dial is built only inside a local request of an app whose toggle is on.

## The emulator networking method (E3, CI only)

The host runs the core TEST KIT (host JVM only; loopback is allowed there and labelled). The emulator runs the NORMAL debug app plus its test APK; nothing test-only is in `app/main`.
Never `adb forward`.

- **Host to emulator**: the job reads the guest's interface address (`ip -o -4 addr show`, recorded in `summary` and the log), the test confirms that interface in-app, and the driver
  runs `adb emu redir add tcp:<hostPort>:11436`. The host client dials `127.0.0.1:<hostPort>`, which is host-side loopback (allowed for the host kit). The QR of the emulator names the
  guest address; the driver rewrites only its `a=` endpoint list to the redirect (the pin and the secret bind the pairing, not the address). If the redirect cannot reach the confirmed
  interface (the virtual Wi-Fi namespace), the case is `BLOCKED(emulator networking)` with `blocked-networking.txt` (interfaces, routes, redirects, guest listeners). It is never worked
  around with a loopback path in the app. The reachability probe is guest-side: the host-side connect to the redirect always succeeds, so the driver holds the connection and treats an immediate close (no listener behind the redirect) as BLOCKED, a connection that stays open as reachable. Every host lender is started with `--loopback` and the driver asserts `LISTEN 127.0.0.1:<port>` in its log before pushing the QR.
- **Emulator to host**: `TestLenderMain` binds the host's `127.0.0.1` in kit mode with `--advertise 10.0.2.2:<port>`; the emulator dials `10.0.2.2` through the emulator NAT. 10.0.2.2 is RFC 1918,
  so it is an eligible destination with no test mode.

Cases (`MeshE3Test`, `PlatformIdentityAndTlsTest`, `WearMeshE3Test`; driver `mesh-android/ci/emulator_mesh.sh`):

| # | Case | How | Notes |
|---|---|---|---|
| 1 | W08 on platform Conscrypt, both roles | `PlatformIdentityAndTlsTest.w08OnPlatformConscryptInBothRoles` runs the kit's `W08Server` in the guest | NOT the topology the brief names; see E-A3 |
| 2 | S pastes the host D's text; typed SAS; ten borrows; two-sided join | `c2`, `join_ledgers.py` (attempt-id join of the emulator's INFER_SENT intent+outcome with the host's INFER_SERVED) | |
| 3 | The emulator lends from the Lend screen; the host kit requester borrows via redir | `c3` | needs the native engine and stories15m (E3_SELF) |
| 4 | The host lender is killed mid-stream | `c4`: the outcome is not Completed; with the native engine SELF then answers locally | the router half is not exercised; see E-A7 |
| 5 | Quiescence | `c5`: 180 s idle with the mesh armed; the emulator's `-tcpdump` capture is read for `tcp port 11436` | |
| 6 | A wrong SAS is refused, both directions | `c6a` (host D types `--sas 000000`), `c6b` (the emulator D types `000000`) | |
| 7 | A Network change closes the listener | `c7`: the driver toggles the guest Wi-Fi (`svc wifi disable`, `enable`) | BLOCKED on an Ethernet-only image |
| W | Wear emulator (API 34): the watch shows its code (D); the host requester joins via redir; one borrow from the host lender at 10.0.2.2 | `WearMeshE3Test.w1`, the same host identity serving as a lender in phase B | If no pairing window opens the driver stops waiting when the instrumentation ends and ALWAYS writes `blocked-networking.txt` (guest `ip addr`/routes, `dumpsys connectivity`, the instrumentation output, and `fail.txt` listing every Network the app saw with its transports and whether the product offers it), plus `logcat-w1.txt`. The result is BLOCKED(emulator networking: the Wear image's only network is classified cellular ...) ONLY when `fail.txt` proves it (the failure is "no WIFI or ETHERNET interface offered", at least one Network was seen, and EVERY seen Network has `wifi=false ethernet=false`; evidence copied to `w1-fail.txt`). Hosted run 49279730996 showed exactly that: one Network, `eth0` 10.0.2.15, `cellular=true`, validated, the active default. The product is right (the mesh never uses cellular; `AndroidInterfaces` is unchanged) and the emulator offers no eligible transport. It is also BLOCKED, as case 7, when the guest has no inet address on wlan0/eth0. Any other no-window outcome (a Wi-Fi or Ethernet Network seen but not offered, no Network line, another error) is a FAIL with the evidence. `bash mesh-android/ci/emulator_mesh.sh --selftest` (run in `build-unit`) pins the parser. |

## Limits (stated plainly)

- **No NsdManager locate**; endpoints come from the QR, a verified HELLO, or the owner typing one.
- **The router cannot yet place work on a phone or a kit peer**: a peer's files and priors come only from a manifest it signed for us, and this phone has no bench source (`ClaimInputs` is
  null: `S2VerifyBenchSource` needs a `BenchDoc` and the S2 verify run produces check results, not throughput). Until the S4 benchmark, "View what I would share" says so, borrowing
  works at the executor level (`MeshNode.executor`, used by the Try screen on the paired device the owner allowed, and by the E3 cases), and a peer enters a router plan only when it
  has a verified manifest.
- **The advisor is unavailable** (one engine handle).
- **The tie key** (`ownNikPin`) is read when the server config is built; a first-ever enable takes effect for the tie-break at the next service start. Placement is correct without it.
- **Stated residual limits** inherited from the design: a same-uid process on the phone can use the Keystore NIK to sign (it cannot read it); with "serve while locked" it can do so
  while locked.
- **Not validated on a device**: the camera scan, real Wi-Fi roaming, StrongBox, screen-off lending, battery and heat.

## Errata (filed here; `ERRATA.md` is not edited)

- **E-A1: `MeshNode` has no requester-only mode.** `enable()` starts the listener on the confirmed addresses. A phone that only borrows (an app has the toggle on) therefore has the
  listener bound on the confirmed address while borrowing is armed; the brief wants "the listener only while lending or in a pairing window". Mitigations built: the node is disabled
  whenever no reason exists, a new peer has no inbound scope, and an unpaired caller is refused before any frame unless a pairing window is open. Proposed core change: `MeshNode.enable(listen: Boolean)`.
- **E-A2: the string `asom.mesh.testLoopback` is in the shipped core.** `LoopbackPolicy.FLAG` and the Linux `JvmNetIf` hold it. Measured in the debug APK: exactly those two classes
  (`apk_policy.sh` prints the holders). The plan's wording "no string" cannot pass with the core as is. `apk_policy.sh` asserts the sharper true thing: the string occurs ONLY in those two core
  classes, no class named `TestOnlySentinel`, none under `xyz/mdhv/asom/mesh/testkit/`, no `FrameTap`; `ASOM_STRICT_LOOPBACK_STRING=1` is the plan's wording (use it when the core stops
  inlining the constant). The gate itself also needs the sentinel class, which the scan proves absent.
- **E-A3: `W08ServerMain` cannot target an external node.** It runs the honest node and the hostile kit in one JVM. The emulator-as-client / emulator-as-server W08 with the host as the other
  side is therefore not buildable from the kit as shipped; W08 runs in the guest (the kit's `W08Server` in the test APK), which is W08 on the platform Conscrypt in both roles over
  the guest's loopback. A host hostile client that dials a given host:port needs a core testkit change.
- **E-A4: `Network.bindSocket` has no hook.** `MeshDialer.connect` opens its own `SocketChannel` and `MeshListener` binds its own sockets; there is no pre-connect hook for a platform to bind
  the socket to a `Network`. `AndroidInterfaceProvider.bindToConfirmed` is provided and tested nowhere but is not callable from the dial path. What enforces "cellular never" today is the
  core's post-connect local-address check (a socket whose local address is not a confirmed address is closed with `local-address-ineligible`, nothing sent) plus cellular never being offered.
  Proposed core change: a `SocketBinder` port on `MeshDialer`.
- **E-A5: the watch's caller form.** A10 lists `peer:`, `local-uid:`, `local-sid:`, `self-ui:ut|ios` and withdraws `self-ui:watch`. The watch's own requester screen uses `self-ui:wear`;
  the owner must rule on it (OD-5).
- **E-A6: `ClaimInputs` is null on the phone** (no BenchDoc source until S4): the phone answers `MANIFEST_UNAVAILABLE` and shows "no capability list to share yet". The seam is wired.
- **E-A7: the E3 failover case is at the executor level.** A kit peer has no manifest, so the router does not plan an attempt on it; case 4 shows the interruption (a typed non-Completed
  outcome after the host is killed) and SELF serving locally, not the router's `X-Asom-Failover`.
- **E-A8: the emulator redirect targets the guest's primary address** (10.0.2.15). An image whose Wi-Fi is 10.0.2.16 may therefore not be reachable: that is the BLOCKED path above, with evidence.
- **E-A9: `PeerAlias` key.** The per-app alias key is a random 32-byte secret in app preferences (the pairing layer owns the app pairing id; the alias is derived from the caller package here).
- `gradle/libs.versions.toml`: unchanged; the pre-added zxing and CameraX versions resolved and built.

## Verification (this builder; E0 and E2 only; nothing here is device or emulator evidence)

Linux x86_64, JDK from the image, Gradle 8.14.3, `ANDROID_HOME=/opt/android-sdk` (platform 35, build-tools 34 and 35). Every line below is copied from a run that happened here.

### Android unit and Robolectric tests (`./gradlew :ledger:testDebugUnitTest :mesh-android:testDebugUnitTest :app:testDebugUnitTest :wear:testDebugUnitTest`, BUILD SUCCESSFUL)

```
ledger (android unit)          tests=14 skipped=0 failures=0 errors=0   (3 new: the v1 to v2 migration on a real SQLite file, a migration missing a column is caught by Room's own validation, the 24 columns equal the entity; 3 fail-closed classification and writer tests)
mesh-android (android unit)    tests=16 skipped=0 failures=0 errors=0   (interfaces, cellular never, VPN only when selected, Network-change reconfirm, lend gate, state bands, Room registry, fail-closed sink, QR round trip, TLS 1.3)
app (android unit)             tests=44 skipped=0 failures=0 errors=0   (7 new: toggles default off, per-app policy needs both switches, the runtime is off until the mesh is on, Devices off-state, Lend gating, the lender and the occupancy decorator)
wear (android unit)            tests=25 skipped=0 failures=0 errors=0   (1 new: Devices with the mesh off shows Amendment 3 and only the switch, the consent step creates nothing)
```

`./gradlew :ledger:lintDebug :mesh-android:lintDebug :app:lintDebug :wear:lintDebug`: BUILD SUCCESSFUL (lint found two errors in my first test code, `remember` returning Unit, fixed).

Built and packaged: `:app:assembleDebug :wear:assembleDebug :app:assembleRelease :wear:assembleRelease` (noop engine) and the test APKs `app-debug-androidTest.apk` (2.4 MB), `wear-debug-androidTest.apk` (2.3 MB),
`mesh-android-debug-androidTest.apk` (12.3 MB, it carries the host test kit for the in-guest W08; the delivered APKs do not).

### APK policy (`bash app/ci/apk_policy.sh --selftest`: 28 `selftest ok` lines; then `bash app/ci/apk_policy.sh`, exit 0)

```
ok: release runtime classpath (:app, :wear)
ok: artifacts of release runtime classpath of :app        (zxing core and CameraX present)
ok: artifacts of release runtime classpath of :wear       (no CameraX)
ok: permissions of merged manifest ... (app, wear; CAMERA in :app only, the permission set above)
scanned app/build/outputs/apk/debug/app-debug.apk: 23143 classes, loopback-flag holders: Lxyz/mdhv/asom/mesh/net/JvmNetIf; Lxyz/mdhv/asom/mesh/net/LoopbackPolicy;
ok: no test-only mesh code in app/build/outputs/apk/debug/app-debug.apk
scanned app/build/outputs/apk/release/app-release-unsigned.apk: 23127 classes, (same two holders)
ok: no test-only mesh code in ... app-release-unsigned.apk
scanned wear/build/outputs/apk/debug/wear-debug.apk: 15156 classes, (same two holders)
ok: no test-only mesh code in ... wear-debug.apk
scanned wear/build/outputs/apk/release/wear-release-unsigned.apk: 15155 classes, (same two holders)
ok: no test-only mesh code in ... wear-release-unsigned.apk
```

The first scan, written to the plan's wording, FAILED on the real APK (the string is in the core's `LoopbackPolicy` and `JvmNetIf`); that is Errata E-A2, and the rule now asserts exactly those two holders.
Only the NOOP variants were built here; the native variants are built by the CI job (the native build needs a llama.cpp fetch and was not run here).

### Bare-JDK `jvmTest` (`env -u ANDROID_HOME -u ANDROID_SDK_ROOT ./gradlew jvmTest --continue`)

The Android modules are absent from that build (`settings.gradle.kts` includes them only with an SDK), exactly as before.

```
core/contract          tests=29 failures=1   <- S3ContractTest "W00 normative vectors hold modulo exactly the S3 additions" (see below)
core/catalogue         tests=49 failures=0
core/routing           tests=59 failures=0
core/inference-api     tests=11 failures=0
core/manifest          tests=142 failures=0
core/mesh              tests=580 failures=0
core/mesh-router       tests=157 failures=0
server                 tests=89 failures=0
```

The one red test is NOT caused by this package: `git status` shows no change under `core/`, `lab/`, `server/`, `engine/` or `desktop/`, and the assertion compares `AsomErrorCode` against the lab's W00 vector (the diff in
its message is a repeated `LEDGER_UNAVAILABLE`). MESH_CORE.md reports `core/contract` green (29, 0 failures) at its own commit; I did not re-run the base commit separately, so I cannot say whether it
was already red at `03a3e2a` or depends on this machine. It is reported, not hidden.

### Not run here, and why

- **Every E3 case** (`MeshE3Test`, `PlatformIdentityAndTlsTest`, `WearMeshE3Test` and the driver `mesh-android/ci/emulator_mesh.sh`, `emu_phone_job.sh`, `join_ledgers.py`): no emulator in this environment. The tests compile and
  package; the driver passes `bash -n`; `join_ledgers.py` was run on synthetic ledgers (10 of 12 attempts joined exits 0 for a floor of 10 and 1 for 12). Whether the console redirect reaches the confirmed
  interface on the hosted image is unknown until CI runs; the driver reports BLOCKED(emulator networking) with evidence if not.
- **The Android Keystore, StrongBox/TEE, the platform Conscrypt, the camera, `ConnectivityManager`, `PowerManager`**: Robolectric has none of them as the real thing; the code paths exist and are covered only by the E3 tests above.
- **The native variants** (`-Pasom.engine.native=true`) of the APKs and their policy scan: CI.
- **The hosted workflow** (`android-mesh.yml`): not run; it is parsed as YAML and passes `desktop/tools/check_workflows.py` (`workflow-law: OK`).
- **A device**: every DV row stays NEEDS-DEVICE-VALIDATION.

## Wear one-click on the emulator: the 600 s timeout of 64b0070 (OneClickWearE2ETest)

Hosted job 151619117130 (android-engine) timed out in the download wait (`OneClickWearE2ETest.kt:87`, the 600 s wait for VERIFIED). The logcat shows the download was enqueued (WorkManager job scheduled
at test start + 3 s) and never ran: `WM-NetworkStateTracker24 initial state = NetworkState(isConnected=false, isValidated=false, isMetered=true)`, then `Constraints not met`, and no
network callback ever fired in the following 10 minutes. The app therefore saw no network at all, so the worker's network constraint was never satisfied. Nothing in the one-click path changed between
d967787 (passed) and 64b0070: the S3 additions (`WearMesh`, Devices screen, ledger v2 migration) are lazy and not on this path, and `storage/` is untouched. The cause of the emulator offering this app no network
for those 10 minutes (the same run's mesh job had a validated cellular `eth0`) is NOT established from the evidence. The test now fails fast (4 minutes to start) and, on any timeout or FAILED state, attaches
the evidence the log lacked: the app's ConnectivityManager view (active network, every network with internet/validated/not-metered/transports, background restriction), the stored download state, the ledger tail and
the semantic tree. A rerun that reproduces the stall will therefore name the cause. EMULATOR EVIDENCE only.
