# s3-ubuntu-touch: Ubuntu Touch as a borrow-only member of the owner's mesh

Package `s3-ubuntu-touch` (S3_PLAN 4.6, design 3.4.6, 4.4, 7.8, 8.6; `platforms/ubuntu-touch.md`). Base: `bf0c3ef`. Nothing here is released; every artifact the workflow
builds is UNSIGNED and named so. **Ubuntu Touch is outside the owner's fleet** (AD-11..AD-16: macOS arm64, a Windows Surface Laptop, Android phones, headless Debian, Arch KDE), so
every device row below stays `NEEDS-DEVICE-VALIDATION` until a device exists, and no hosted run closes one.

## What this package is

The Ubuntu Touch node (`ubuntu-touch/jvm/ut-host`, behind the QML app) is now a mesh REQUESTER:

| Rule | How it is built | Where it is proved |
|---|---|---|
| Pairs as **D** | `pair.open` opens `MeshNode.openPairingWindow()`; the owner TYPES the code the other device shows (`pair{confirm,value}`) | `MeshHostTest`, the two-process scenario |
| Listener only during the **120 s** window, on a confirmed **WIFI or ETHERNET** interface | `UtMeshHost.pairOpen` needs a confirmed network, binds only that network's addresses, closes at 120 s or when the ceremony ends | `MeshHostTest.theListenerExistsOnlyInsideTheWindowAndClosesWithIt` (both kinds), `anEnabledNodeWithNoWindowBindsNothing`, the scenario reads `/proc/net/tcp` |
| CELLULAR, OTHER (and OVERLAY) cannot be confirmed | core `KIND_NOT_CONFIRMABLE`; an OVERLAY interface is shown as `other` | `MeshHostTest.onlyWifiAndEthernetCanBeConfirmed` |
| Dials only while **focused** (L-UT1) | the UI's `active` heartbeat (at most 10 s old) gates the reason token (`UtMeshHost.reason()`), every peer attempt (`FocusedPeerExecutor`) and every window | `MeshHostTest.pairBorrowFiveTimesAndFocusGating`, the scenario's focus step |
| `callerPkg` `self-ui:ut` | `UT_CALLER_PKG` on every request | `ContractLedgerTest`, `MeshHostTest` |
| **Keyless** | no `CloudExecutor`, no vault, no key frame; `cloudBanned = true` in the app policy | `NoCloud` in `MeshHost.kt`, `ErrorMapping` |
| **File NIK**, memory-only leaf | `FileNikStore(identity/nik.p8)` outside the ledger directory, `MemoryLeafStore`, `FileRegistryStore` | `MeshHostTest` (a real NIK file), UI text |
| Ledger rows are contract `RouteRecord`s | `FileLedger` appends `ContractRows` (JCS lines); the mesh and the session share ONE file object | `ContractLedgerTest` |
| No discovery | there is no mDNS, no scan and no broadcast; an address comes from the QR or from the owner typing it (`peer.endpoint`) | `MeshFramesTest` (`net.discover` is an unknown type) |

At rest the NIK is protected **only by the file system** (fscrypt, if the user turned it on); the Devices screen says so in words (`keyNotice`).

## The listener and dialler are not in ut-host

`SourceHygieneTest` and `tools/check_law.py` keep their rule "no listener or dial API in any ut-host main source". It holds because the listener and the dialler live ONLY in
`:core:mesh` behind `MeshNode`; the host calls `MeshNode` and never opens a socket. Both checks say so in their text and now also require that the host reaches the network through
`MeshNode`. `ut-host` depends on `:core:contract`, `:core:manifest`, `:core:mesh`, `:core:mesh-router`, `:node-core` and (self-test only) `:conformance-runner`.

## Closed message types added to `asom-ut-ctl/1` (private to the app; NOT the v1 HTTP contract)

UI to node: `net.list`, `net.confirm{id}`, `net.unconfirm{id}`, `pair.open`, `pair.cancel`, `peer.op{peer,op}` (op: `suspend`, `restore`, `forget`), `peer.grant{peer,borrow,status}`,
`peer.endpoint{peer,addr,port}`. Reused, with a meaning: `pair{op:confirm,value}` is the TYPED code; `revoke{peer}` is revoke; `peers{op:open}` answers with detail objects
(`peer`, `alias`, `status`, `borrow`, `state`). `pair{op:begin}` (S2: "scan this QR") and `pair{op:approve}` stay `UNSUPPORTED_BY_DRIVER`: this node never scans.
Node to UI: `net{list}`, `pair.window{qr,png,windowMs,port,addrs}`, `pair.state{state,detail,peer}`, `mesh.result{what,code}` (`what` is a closed set of eight words).
Decoding is strict and closed (unknown members refused; `peer.grant` carries exactly Borrow and Status, nothing else can be granted from the phone). No new HTTP endpoint, no new header.

## Errata (ERRATA.md is not edited; the readings taken are here)

| id | what | reading taken |
|---|---|---|
| ERR-UT3-1 | The brief says "replace lab `:json` / `:manifest` / `:ledger-model` with `:core:manifest` / `:core:mesh`". The M01-M03 self-test checkers exist only in the lab's `:conformance-runner` (the promoted copy is in `core/mesh/src/test`). | ut-host's own code uses only the promoted packages (`xyz.mdhv.asom.manifest.json`, `xyz.mdhv.asom.mesh.ledger`). `:conformance-runner` stays as an `implementation` dependency for `SelfTest.vectors` ONLY, so the lab json is still on the class path and in the jar. `check_law.py` now fails on any other `xyz.mdhv.asom.lab.*` import. The jar is 10.6 MB (S2: 4.2 MB): the mesh, the router, zxing and the lab. JNA is excluded. Promoting the three checkers would remove the lab from the jar; it needs a change outside this package. |
| ERR-UT3-2 | `FileLedger` moves to the contract `RouteRecord` (A9 columns). | On disk a row is the same JCS object as S2 (34 columns, all present, null when unset), so an S2 file is read unchanged: a DUAL READER, no migration, no file rewritten (`ContractLedgerTest.rowsTheS2BuildWroteAreReadUnchanged`). The A6 members (`failover`, `adviceCode`, `adviceDetail`) are written only when set and optional on read. A row that breaks a row rule is refused before any byte is written (`LedgerWriteException`; fail closed). |
| ERR-UT3-3 | `MeshNode` couples dialling to `enable()`, and `enable()` and the housekeeping tick bind the listener on every confirmed address. A borrow needs the node enabled; the brief forbids a listener outside the window. | `UtInterfaceProvider` hides the interfaces' ADDRESSES from the paths that bind (the housekeeping thread, recognised by its name `asom-mesh-housekeeping`, and a thread-local set around the host's own `enable`/`confirm`/`disable` calls) unless the window is open. The dialler's own check reads the real addresses. Proved by `anEnabledNodeWithNoWindowBindsNothing` (an enabled node, 1.5 s of ticks, nothing bound) and by the scenario's `/proc/net/tcp` reads. **This depends on a core thread name and is a workaround for a core limitation** (desktop records the same limit as ERR-S3-DK-2 and keeps the listener bound). A core change that lets a node dial without binding would remove it. |
| ERR-UT3-4 | The router's TERMINAL row of a peer serve carries `phase=OUTCOME`, `attemptId` and `attemptIndex` (L-L18). The lab row rule R-terminal ("a terminal row has no phase") rejects it. | Found by the first borrow (`terminalRowLost`). `ContractRows` applies every row rule except that one; the desktop sink applies none. |
| ERR-UT3-5 | The contract's echo header for a peer serve is `peer:<alias>/<model>` and for a local serve `local:<model>`; the UTC03 vectors held the S2 forms (`peer/<model>`, `local/<model>`). | The five peer vectors and the local one are updated (the alias is the vector's own `peerAlias`), the family version is `0.2.0`, `INDEX.json` regenerated. UTC05-011 and UTC05-001 now expect `mesh.result` for the typed code and for revoke (the production child has the mesh host; the in-process reference is built with the same wiring). The frozen-enum test (`Egress.PEER` may not appear in the host) is replaced by "the host reaches the network only through `MeshNode`", because a peer row is now legitimate. |
| ERR-UT3-6 | The QR is a PNG rendered by zxing-core over stdio (`pair.window{png}`), but the plain-text law (`tools/check_qml_text.py`, not this package's file) admits no `Image` type. | `QrView.qml` paints the PNG with a `Canvas` (`loadImage` of a `data:` URL, `drawImage`). Verified with Qt 5.15 here (the PNG draws; screenshot `ut-page-Devices-2-window.png`). NOT verified on the real Lomiri toolkit or on a phone. If a device refuses `data:` URLs the page shows an empty square and the code is still readable from `pair.window{qr}`; no such fallback text is shown today. |
| ERR-UT3-7 | `ASOM_UT_MESH_PORT` (digits, 1024-65535) moves the pairing listener off 11436. | It exists so two nodes can share one CI machine. It can only change WHICH port the window binds, never whether or when. Anything else is ignored. |
| ERR-UT3-8 | The borrow path has a `LocalExecutor` that always answers `LOCAL_ENGINE_ABSENT` (the pipeline is "LocalExecutor + PeerExecutor"). | The phone's own llama.cpp engine serves the Try page's local answers (S2); it is not a route in the mesh pipeline, so `self` has `hasEngine = false` and is never planned. Using the on-device engine as a router tier is a later change. |
| ERR-UT3-9 | Peers are named in frames by their node tag (16 characters); `Pin.fromNodeId` is tried first, then the tag. | A tag that matches no row answers `NO_SUCH_PEER`. |

## AppArmor

The policy groups are unchanged: `networking`, `keep-display-on`, `camera`, `content_exchange_source`. Pairing and borrowing need **only the `networking` group** the app already has
(no `location`, no `push-notification-client`, no Bluetooth, no `usermetrics`); `apparmor-ci/check-groups.py` pins the group set to exactly these four and the `click` job
runs it, and `check_law.py` forbids `unconfined`, location and push. Whether the confined app may BIND a listening TCP socket on the Wi-Fi address with that group is a device
question (DV-UT-S3-02); the CI approximation (`apparmor-ci/run-approx.sh`) is CI-APPROX, not device evidence.

## Verification (what ran in the container that built this, and what did not)

Ran here (x86_64 Linux, JDK 21, Qt 5.15.13, Python 3.12):
- `./gradlew -p ubuntu-touch/jvm utTest`: BUILD SUCCESSFUL, **89 tests, 0 failed, 0 skipped** (S2: 73). New: `MeshHostTest` (6), `ContractLedgerTest` (5), `MeshFramesTest` (5); `SourceHygieneTest` (9) was reworded; UTC01-UTC06 pass with the edited vectors.
  `MeshHostTest` pairs a real second `MeshNode` over loopback sockets (the core test policy), types the code, and runs five borrows with a scripted engine.
- `tools/check_law.py` (and `--selftest`), `check_tokens.py`, `check_texts.py`, `check_qml_text.py` (and `--selftest`), `regen_utc_index.py --check`, `isolation.py` (check 4): all OK.
- `utNodeJar` then `tools/check_jar.py` (selftest, `--profile=ut` session, `--fake-ui` against `tests/fake_node.py`: 48 identical frames): OK.
- QML under xvfb with the Lomiri STAND-IN: all nine test files pass (`tst_Devices` 8, `tst_Frames` 11, `tst_Models` 10, `tst_NodeModel` 12, `tst_Text` 9, others); `tst_Devices` writes four screenshots (`ut-page-Devices-1-networks.png` ... `4-try.png`). The fake node pairs nobody: SYNTHETIC.
  Without xvfb (the offscreen software scene graph) the `grabImage` calls of the existing S1/S2 page tests fail with "Image is empty"; that is the known limit recorded in ERR-UT-QML-1, not a regression.
- `tests/mesh/ut_mesh_two_process.py`, x86_64, as uid 65534: the desktop node (installDist) and the UT host jar on a four-module JDK (`--limit-modules java.base,java.logging,jdk.crypto.ec,jdk.unsupported`), on an RFC 1918 address of an
  `eth0` interface classified `ethernet`: interface refusals, no listener before the window, listener only on that address inside it, a wrong code three times (ABORTED, nothing paired), the right code (paired both sides, desktop CLI under a real pty),
  grants, an unfocused borrow refused with no connection to the desktop port and no new ledger row. **Without llama.cpp**: the borrow, the five-borrow count and the two-sided join steps need the native engine and did not run here.

NOT run here (CI-ONLY or device-only):
- every `ubuntu-24.04-arm` step: the desktop installDist and llama.cpp built natively on aarch64, the UT host on the jlinked aarch64 runtime, the five stories15m borrows and the `attemptId` joins (a local native build of llama.cpp was started and stopped for memory);
- the real `Lomiri.Components` run of `tst_Devices.qml` and the `Canvas` data-URL QR on it; `clickable build` and click-review; the arm64 click (E1); `check_click_tree.py` on a built tree; the AppArmor approximation job;
- JDK 17 (only 21 here); the workflow file has been parsed as YAML only (no actionlint, never run on GitHub);
- confinement, Lomiri, a phone's network stack, fscrypt, the lifecycle on a device, a real Wi-Fi interface (here a wired interface is used on purpose: a phone uses Wi-Fi and the runner uses Ethernet, both LAN kinds).

## Device rows (NEEDS-DEVICE-VALIDATION)

`ubuntu-touch/docs/DEVICE_CHECKLIST_UT.md`, section "S3": DV-UT-S3-01 .. 08. None is closed by anything in the repository.

## Not built

- The on-device engine as a router tier (ERR-UT3-8); a lender role (UT never lends); manifests and benchmark claims from the phone; scanning a QR with the camera (the group is declared, the scan is not built: the owner types the other device's code and the other device scans this one).
- A fallback text for the QR when `Canvas.loadImage` refuses a data URL (ERR-UT3-6).
- Cloud models from the phone: it holds no keys, by design.
