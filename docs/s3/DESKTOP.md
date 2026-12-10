# s3-desktop: the desktop node as a mesh member (PARTIAL: stage A, the node runtime, built)

Status: the first slice (control verb set, trust gate, NIK store, key vault, weak-host and firewall rule helpers) and stage A (the node runtime) are built and tested on Linux x86_64 here.
Stage B (app-ui Devices and Keys screens, packaging beyond the launcher flag, the per-runner integration set, Windows and macOS runtime) is NOT built. This page says which is which.
Hosted CI results are VIRTUALIZED and are not device evidence. Windows and macOS items are CI-only; none was run in this session. No hosted CI run has happened.

## Built and tested here

| Item | Where | Test |
|---|---|---|
| Control command set (OD-S3-1): the twelve S2 wires keep their names and order, plus `mesh-enable mesh-disable mesh-status pair-show pair-join peer-grant peer-revoke peer-suspend peer-forget manifest-show manifest-share advisor trace-on trace-off trace-export route-log keys-add keys-list keys-remove identity-wrap infer`. Streamed answers (`ledger-export`, `trace-export`, `route-log`, `chat`/`infer`) are chunk frames `{chunk, more:true}` ended by a frame with `more:false`. | `node-core/.../control/ControlFrames.kt` | `ControlFramesTest`, `MeshCliTest` |
| `requiresTtyConfirmation` on the 13 trust-raising verbs; `lend` and `advisor` raise trust only with `mode` on (fail closed). The trust gate answers FORBIDDEN without a verified tty and never calls the handler; on Windows the socket refuses them always. It is now a streaming handler and names why the tty was refused. | `TrustGate.kt` | `TrustGateTest`, `MeshControlHandlerTest` (13 verbs, handler reached 0 times) |
| **Linux tty handoff transport** (S3_PLAN 4.7): the CLI sends its controlling terminal with the request as an `SCM_RIGHTS` descriptor (JNA 5.19.1, declared in `node-core/build.gradle.kts`, same version as `winplatform`); the daemon reads the preamble with `recvmsg`, takes the caller pid from `SO_PEERCRED`, requires a character device whose `st_rdev` equals `tty_nr` of `/proc/<pid>/stat` (`TtyCheck`), then prompts on and reads from that descriptor itself (poll, echo off through termios for secrets, restored in `finally`). A frame byte instead of a preamble is left in the stream (no desync). | `node/.../linux/control/Libc.kt`, `TtyHandoff.kt`, `LinuxControlTransport.kt`, `ControlServer.kt` | `TtyHandoffProcessTest` |
| T17(g) limit, stated again: a same-uid pty allocator passes the check. The accepting test uses one (`pty_driver.py`); the refusing tests are the evidence the check means something. | | |
| **`asom-node` starts the control socket** (the `control-socket` not-yet-implemented declaration and the `D23/D25` marker are removed from `ControlServer`, the selftest and the status). `NodeMain` creates the state directories (`platform.prepare`), opens the ledger, builds `MeshService` and the `MeshControlHandler` behind the gate, and closes them in reverse order at shutdown. A platform without a control socket (a fake, Windows, macOS here) still prints `control-socket=NOT_YET_IMPLEMENTED`. | `Main.kt`, `NodeRuntime.kt` | `NodeMainTest`, `LauncherProcessTest` (the real launcher binds exactly one unix socket, the control socket, and no mesh listener) |
| **MeshService**: `MeshNode` over the file NIK (created only by `mesh-enable`), `FileRegistryStore`, the desktop ledger as the fail-closed `MeshLedgerSink`, `DesktopSituationProbe` (provider FSM, power, thermal, installed models by catalogue hash), `FsmLenderPolicy` (serve only in SERVING), the lender engine as `LocalEnginePort` over a `QueueCountingEngine` (occupancy; `engine/` is not changed), the drain driver (INFLIGHT_DONE / GRACE_EXPIRED), confirmed networks persisted (`mesh-state.json`, 0600, never an address). Lending is never persisted: a node starts with lending OFF. | `node-core/.../mesh/` | `MeshServiceTest` (two real nodes in one JVM) |
| Listener rule: the mesh listener is opened only on a confirmed interface and only with a reason: lending (SERVING or DRAINING), an open pairing ceremony, or a borrow in progress (see ERR-S3-DK-2); otherwise it is closed and a connect is refused. | `MeshService.listenerReason`, `reconcile` | `MeshServiceTest`, `MeshProcessIT` |
| **Borrowing** through `MeshPipeline` with three executors: this machine's engine, a paired peer (`MeshNodePeerExecutor` over the real `MeshNode`) and an honest cloud stub. The requester freezes a snapshot: its own view, each routable peer's banded STATE (one request, LOCAL_CALLER_REQUEST) with files from the peer's `held` hashes through its catalogue, DECLARED class priors, tie key from its pin. Failover before commit with `X-Asom-Failover`; an in-band `MESH_STREAM_INTERRUPTED` after commit. `route-log --explain <model>` prints the plan and every exclusion code. | `MeshBorrow.kt` | `MeshServiceTest` (3 streamed requests by a peer, failover, mid-stream interruption), `MeshProcessIT` |
| **Pairing by link + typed code**: `pair show` (link, UTF-8 half-block QR through zxing-core 3.5.4, then the typed code read by the daemon from the handed tty, three wrong codes end the ceremony), `pair join <link>` (the daemon prints the code, asks, approves). `peers grant/revoke/suspend/restore/forget`, `manifest show/share`, `lend on/off`, `lan confirm`, `mesh enable/disable/status`. | `MeshControlHandler.kt`, `MeshCli.kt` | `MeshControlHandlerTest`, `MeshProcessIT` |
| **Exports** are written by the CLI as its own uid with `O_CREAT|O_EXCL|O_NOFOLLOW`, 0600; an existing path or a symlink (also a dangling one) is refused and its target untouched; no command carries a path to the daemon. | `cli/ExportFile.kt` | `ExportFileTest` |
| **Keys**: `keys add` (the daemon reads the vault passphrase twice and the key from the handed tty, echo off, and writes the PBKDF2 (600k) + AES-GCM vault itself), `keys list` (names only), `keys remove`, `unlock`. | `MeshControlHandler.kt`, `vault/` | `TtyHandoffProcessTest` (no echo), `MeshControlHandlerTest` |
| **Leak greps with a positive control**: the key and the passphrase were searched in every file under both nodes' directories (state, data, ledger, the borrower's trace file (`mesh trace on` before the borrowed requests; asserted non-empty before the grep), vault excluded and checked separately, daemon stdout/stderr), the decrypted peer frames (core `FrameTap`, each `payloadB64` decoded) and a recording proxy's capture of the CLI-to-daemon socket traffic (bytes and descriptors forwarded unchanged, run in the CLI's terminal session). Zero hits; the vault decrypts to the key; the proxy log contains the `keys-add` request. | `MeshProcessIT`, `MeshControlHandlerTest` | |
| Advisor wiring: `advisor on <model>` builds a SECOND engine instance through a factory (the node's default is a second `EngineWiring.detect`); the serving engine, and the engine its counting wrapper wraps, are refused as the advisor's. Without a second engine the advisor is `unavailable`. | `MeshBorrow.advisorOn`, `Main.kt` | `MeshServiceTest` (unavailable, refused the serving engine, on with its own engine) |
| Trace: `trace-on/off/export` through core's `FileTraceSink` (state directory only, 0600). The sink is per-run: `status` reports the live sink, and a node start clears `trace` and `advisorModel` in the state file. | `MeshBorrow.kt` | `MeshControlHandlerTest` |
| CLI: `asom status` asks a running node (`"source":"live-node"`), else the local snapshot; all verbs of `desktop/docs/MESH_CLI.md`; `asom doctor` prints the nftables rule (never applies it), reads `nft -j list ruleset` read-only (`present`, `absent`, `unknown`) and the IC-1 line; `mesh status` shows the weak-host line on Linux. | `cli/MeshCli.kt` | `MeshCliTest` |
| **Real-process tests**: the installed launchers as uid 65534 (or the test's user); raw client in Python (`uds_client.py`: no preamble, `N`, `/dev/null`, a pipe, a regular file, two descriptors, three descriptors, a bare `T`) for 13 verbs x 8 modes = 104 FORBIDDEN, and the daemon's open-descriptor count is unchanged afterwards; the real CLI with no terminal; the real CLI under a pty (`pty_driver.py`); cross-uid via a TEST-ONLY socket directory (0711, socket 0666, built by the fixture, never the production path) so connect succeeds and `SO_PEERCRED` itself answers FORBIDDEN; the production runtime directory is 0700 and the production server refuses a wider one; **two real `asom-node` processes** (the real `NodeMain` through the test launcher, `-Dasom.mesh.testLoopback=true`) paired by link and typed code (a wrong code refused three times first), three streamed borrowed requests, the lender SIGKILLed (failover to the borrower's engine, asserted by `attempts >= 2` in the end frame), restarted, revoked (no frame to a revoked peer). | `node/src/test/...`, `node/src/test/python/` | `TtyHandoffProcessTest`, `MeshProcessIT` |
| Test kit (D-S3-6): `NodeTestLauncher`, the scripted lender engine and the frame tap are in `node-core` testFixtures; `:node-core:testkitInstall` and `:node-core:testkitDist` collect the core jars, `:node:testkitInstall` and `:node:testkitDist` add the Linux host (a launcher needs a platform, so the runnable zip is the `:node` one). Never part of a package. | `node-core/build.gradle.kts`, `node/build.gradle.kts`, `src/testkit-bin/` | `MeshProcessIT` runs from it |
| Launchers pass `--add-opens=java.base/sun.nio.ch=ALL-UNNAMED` (Gradle scripts, `build-app-image.sh`). `jlink-modules` check still equals derived + excluded with JNA and zxing shipped (`jdk.net` already present). | `desktop/node/build.gradle.kts`, `desktop/packaging/linux/build-app-image.sh` | `check-jlink-modules.sh` |
| Linux NIK (core `FileNikStore`, 0600, never at start), the TLS leaf is memory only (only `nik.p8` in the identity directory), `DesktopKeyVault`, weak-host rule and Windows firewall rule helpers, config `meshPort` (default 11436). | first slice | `LinuxNikStoreTest`, `DesktopKeyVaultTest`, `HostExposureTest`, `MeshServiceTest` |
| Workflow `desktop-mesh.yml`: node-core tests on six runners (+ informational macos-26-intel), Linux: law check, node tests including the real-process tests, the testkit zip. | `.github/workflows/desktop-mesh.yml` | parses (`check_workflows.py`); not run |

## Not built (BLOCKED or NOT DONE; none of this is claimed)

- **macOS tty handoff** (`LOCAL_PEERPID`, `proc_pidinfo`) and the macOS and Windows control transports. On those hosts every trust-raising verb is refused (no transport); nothing was run on them.
- **Windows**: `--interactive` in-process verbs (D-S3-14), the adapter reader (IfType, NetworkGuid, LUID, NLM), the firewall gate wired to the listener, DPAPI vault, CNG NIK. `asom mesh firewall` answers NOT_IMPLEMENTED (the rule printer exists in `MeshFirewall`, not wired to the verb).
- **macOS**: network-change events, Keychain vault, Secure Enclave NIK. D-S3-13 (the S-M3 hardened launcher is not built; a same-user injection into the unsigned JVM that holds Keychain BYOK keys is a stated limit) is not yet in a Keys screen because the screen is not built.
- **Cloud members**: the borrow pipeline's cloud executor refuses every attempt without sending anything and no provider has a key in its frozen view. `CloudExecutorImpl` is internal to `:server`, and the drivers are not reachable from the node. The vault holds keys; nothing uses them.
- **Requester-side manifests**: borrow does not fetch a peer's manifest; priors are DECLARED class priors. A lender serves a manifest only with the owner's approval and a verified S2 bench, which this node does not have (`manifest show` says so).
- **`asom identity wrap`**: BLOCKED(core): `FileNikStore` has no re-wrap of an existing key. The verb answers NOT_IMPLEMENTED.
- **Advisor on a real second llama.cpp handle**: the wiring is built and tested with fake engines. Whether the native runtime supports two handles was NOT run (no native library was built or loaded in this session). Until then the advisor is `unavailable` on a real node, and no engine is ever shared.
- **`asom watch`, `bench`, `install`, `uninstall`, `upgrade`, `rollback`**: still stubs. `asom pair show --name` is refused.
- **app-ui**: Devices and Keys screens, the mesh role in Status, peer rows in the ledger view, "Use my devices", Compose tests and screenshots (E2).
- **Packaging**: the no-testkit/no-FrameTap package check, systemd `StandardOutput=null` and `User=asom` review, `NSLocalNetworkUsageDescription`, `.deb/.rpm/tarball/MSI/dmg/pkg` (E1). The `jlink-modules.txt` and the check were not changed.
- **Integration set**: llama.cpp-backed borrow/lend and stories15M on a runner, W08 against the packaged node in both roles, the tcpdump 3-minute quiescence capture, the C18 netns weak-host test, the Windows firewall gate (refuse without the rule, refuse without `profile=private`), the macOS network-change close, the advisor two-engine test, every non-Linux runner, every Linux arm64 run.
- **The QR was not scanned**: the half-block art is drawn with filled blocks for dark modules; on a dark terminal that is an inverted code and some scanners need the link instead. Only the link path was exercised.
- **Linux dedicated-user (system) mode** end to end (`/var/lib/asom`, group `asom` on the socket) was not run; the handoff and the production directory rule were run in user and foreground mode.

## Trust-verb model (as implemented)

1. The caller's request carries a command and arguments. The daemon decides trust-raising from the command and, for `lend` and `advisor`, from `mode`.
2. Unix: needs a `VerifiedTty` in the `CallerIdentity`, which only the handoff creates (preamble, `SO_PEERCRED` pid, character-device and `tty_nr` match). Windows socket: never.
3. The daemon asks on that terminal, whatever the verb: y/N, the typed code, the key, the passphrase. A secret is never a frame.
4. Residual limit T17(g): a same-uid process that allocates a pty can pass the handoff. This is a stated limit, not a defence.

## Errata

- ERR-S3-DK-1: this package ships stage A and the first slice. The remaining acceptance items (1-9 of the package brief) are open. Acceptance 6 holds on Linux for the verbs and the cross-uid check (`TtyHandoffProcessTest`) and is not run on Windows or macOS; acceptance 7 holds for the exports and for every verb (no argument names a daemon-side path, `ExportFileTest`); acceptance 8 holds for the leaf and for the test kit being outside every package, and the package-level check is not built.
- ERR-S3-DK-2: `MeshNode` (core, not changed here) binds its listener in `enable()` and refuses to dial while disabled. A borrowing node therefore keeps the listener bound on the confirmed address for the request plus `borrowLingerMs` (3 s). The brief's "only while lending or pairing" holds for lending and pairing and is widened by this one reason; the TLS handshake still needs a paired peer and quiescence (no dial or frame without a reason token) is core's. A change in core (a dial-only enable) removes it.
- ERR-S3-DK-3: `identity wrap` is BLOCKED(core), see above.
- ERR-S3-DK-4: the descriptor number of the socket channel is read through `sun.nio.ch` internals, so the launchers carry `--add-opens`. A JDK that refuses it leaves the handoff unavailable and every trust verb FORBIDDEN. JDK 22+ `java.lang.foreign` would remove the need; the build targets 17.
- ERR-S3-DK-5: the glibc `struct termios` layout (60 bytes, `c_lflag` at offset 12) is assumed for the echo switch; musl is not supported and not tested. If echo cannot be switched off, a secret is not read.
- ERR-S3-DK-6: after a restart, the paired peer is used again at once in the test (no cool-down observed); the router keeps a failed peer out only through its own reservation residue and breaker, which this snapshot does not carry between requests beyond the pipeline's own books.

## Verification

Run on Linux x86_64 in this session (JDK 21, Gradle 8.14.3, as root, children as uid 65534 through `setpriv`):

```
./gradlew -p desktop :node-core:test :node:test      node-core 145 tests, node 149 tests, 0 failed, 0 skipped
./gradlew -p desktop :packaging:windows:winplatform:test :packaging:macos:macplatform:test :app-ui:compileKotlin :app-ui:compileTestKotlin
    winplatform 170 tests, 143 passed, 27 skipped on Linux; macplatform 166 tests, 155 passed, 11 skipped on Linux
python3 desktop/tools/check_law.py                    law: OK
python3 desktop/tools/check_workflows.py              workflow-law: OK
bash desktop/packaging/linux/check-jlink-modules.sh   jlink-modules: OK
./gradlew -p desktop :node-core:testkitDist :node:testkitInstall   asom-node-testkit-UNSIGNED-not-for-release.zip
```

Lines the tests printed (LAB, VIRTUALIZED, NOT DEVICE EVIDENCE):

```
MeshProcessIT: wrong code refused x3, then paired; 3 streamed requests served by the peer process (E0 loopback, VIRTUALIZED)
MeshProcessIT: key/passphrase leak grep: 69 files, 206 decrypted peer frames, proxy capture 517 bytes: 0 hits; positive control: vault decrypts to the key
TtyHandoffProcessTest: 104 (verb, raw-client mode) cases FORBIDDEN, 0 state changes; mesh-status still answers
TtyHandoffProcessTest: cross-uid via the test-only socket directory (0711 dir, 0666 socket): accepted=1, denied by SO_PEERCRED=1, handler reached 0
TtyHandoffProcessTest: pty-driven asom mesh enable and keys add succeeded; declined answer changed nothing; no echo of key or passphrase (T17(g) limit: same-uid pty allocator)
MeshControlHandlerTest: 13 trust-raising verbs FORBIDDEN without a terminal, handler reached 0 times
```

Not run: anything on Windows or macOS, any hosted CI, any native-engine or llama.cpp test, the Linux arm64 runner, the packages.
