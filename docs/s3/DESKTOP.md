# s3-desktop: the desktop node as a mesh member (PARTIAL)

Status: the first slice of the package is built and tested on Linux x86_64 here. Most of the package is NOT built. This page says which is which.
Hosted CI results are VIRTUALIZED and are not device evidence. Windows and macOS items are CI-only; none was run in this session.

## Built and tested here

| Item | Where | Test |
|---|---|---|
| Control command set extended (OD-S3-1): `mesh-enable mesh-disable mesh-status pair-show pair-join peer-grant peer-revoke peer-suspend peer-forget manifest-show manifest-share advisor trace-on trace-off trace-export route-log keys-add keys-list keys-remove identity-wrap infer`. The twelve S2 wires keep their names and order. | `node-core/.../control/ControlFrames.kt` | `ControlFramesTest` |
| `requiresTtyConfirmation` on the 13 trust-raising verbs (mesh-enable, lan-confirm, pair-show, pair-join, pair-confirm, peer-grant, restore, manifest-share, lend, advisor, keys-add, unlock, identity-wrap). `lend` and `advisor` raise trust only with `mode` on (`ControlCommand.raisesTrust`). | same | `ControlFramesTest`, `TrustGateTest` |
| Trust gate: a trust-raising request without a verified tty is FORBIDDEN and never reaches the handler; on Windows the socket refuses them always ("use the desktop app"). | `node-core/.../control/TrustGate.kt` | `TrustGateTest` |
| The tty rule (character device, fd tty_nr equals the caller's controlling tty, uid allowed), `/proc/<pid>/stat` parsing past a hostile `comm`, glibc rdev to tty_nr. Pure functions. | `TtyCheck` | `TrustGateTest` |
| Linux NIK via core `FileNikStore` (0600, outside the ledger directory, optional passphrase wrap). Created only by `nikSigner(createIfAbsent = true)`, never by looking. `NotYetImplementedNikStore` is deleted. | `node/.../linux/LinuxNikStore.kt`, `NikStore.nikSigner` | `LinuxNikStoreTest` |
| The TLS leaf key (core `MemoryLeafStore`) is on no file after issue; only `nik.p8` exists. | | `LinuxNikStoreTest` |
| `DesktopKeyVault` and `FileKeyVault`: PBKDF2-HMAC-SHA256 (>= 600 000) into AES-256-GCM, names inside the ciphertext, 0600, atomic write, symlink refused. Positive control: the vault decrypts to the key. | `node-core/.../vault/` | `DesktopKeyVaultTest` |
| Linux weak-host rule: `WeakHost.nftRule` (printed, never applied, interface names validated), `WeakHost.check` (read-only parse of `nft -j list ruleset`; unreadable is `unknown`, never `absent`), the IC-1 line. | `node-core/.../mesh/HostExposure.kt` | `HostExposureTest` |
| Windows firewall rule: `MeshFirewall.printed` (exact `netsh` line with `profile=private`, `remoteip=localsubnet`, `interfacetype`) and `MeshFirewall.satisfies` (the read-only check needs all scopes). | same | `HostExposureTest` |
| Config `meshPort` (default 11436, never 11435). | `NodeConfig` | existing `NodeConfigTest` |
| Workflow `desktop-mesh.yml`: node-core tests on the six runners (+ informational macos-26-intel), node tests on Linux, arch asserted. | `.github/workflows/desktop-mesh.yml` | not run (no hosted CI here) |

Commands run: `./gradlew -p desktop :node-core:test :node:test` (all pass), `:packaging:windows:winplatform:test` (170 tests, 143 passed, 27 skipped on Linux), `:packaging:macos:macplatform:test` (166 tests, 155 passed, 11 skipped on Linux), `:app-ui:compileKotlin`.

## Not built (BLOCKED or NOT DONE; none of this is claimed)

- **tty handoff transport.** The SCM_RIGHTS fd pass, `SO_PEERCRED` ucred pid via JNA, and the fstat of the received fd are not written. Only the decision rule (`TtyCheck`) and the gate exist. Until the transport exists, every trust-raising verb over the Linux socket is FORBIDDEN, which is the safe failure. macOS `LOCAL_PEERPID` / `proc_pidinfo` is not written.
- **ControlServer is not started by `asom-node`.** The `control-socket` not-yet-implemented declaration therefore stays (selftest still reports it). The TrustGate is not yet wired between `ControlServer` and a real handler. No handler for the new verbs exists.
- **MeshService** (MeshNode, MeshPipeline, router, FileRegistryStore, DesktopSituationProbe, QueueCountingEngine, cloud members, MeshTrace sink), the advisor second engine (stays `unavailable`; the two-handle test was not run), the listener and its gates, the 120 s pairing window.
- **Interfaces and confirmation**: the Windows adapter reader (IfType, NetworkGuid, LUID, NLM category), the macOS helper network-change events and fingerprint, `asom lan confirm`, the `asom doctor` verb that prints the nft rule and reads the ruleset. Only the pure rule helpers exist.
- **Other key vaults**: macOS Keychain via the helper, Windows DPAPI, the daemon-side keys-add/unlock flow, the control-socket recording proxy and the leak test over logs/ledger/trace/journal/frames. Only the vault itself and its positive control are tested.
- **macOS and Windows NikStores** (Secure Enclave sign command, CNG) are not adapted; they inherit the default `nikSigner`, which throws `NotYetImplementedException`.
- **CLI verbs** (mesh, pair, peers, manifest, keys, unlock, identity wrap, advisor, lend, chat, route-log, ledger export, doctor), QR rendering (zxing-core), JNA dependency in node-core.
- **app-ui** Devices and Keys screens, mesh role in Status, peer ledger rows, "Use my devices"; Compose tests and screenshots.
- **Packaging**: jlink `jdk.net`, `NSLocalNetworkUsageDescription`, systemd `StandardOutput=null` and `User=asom`, the no-testkit/no-FrameTap package check, `.deb/.rpm/tarball/MSI/dmg/pkg`.
- **Testkit** (`NodeTestLauncher`, `testkitDist`, pty_driver.py), all integration tests (pairing, borrow/lend, failover, revoke, W08 against the packaged node, tcpdump quiescence, C18 netns, Windows rule gate, macOS network-change close, advisor two-engine).
- **Windows `--interactive`** in-process verbs (D-S3-14).
- User-mode `shared-uid` label: the Linux store exposes it as `selfReportedHostLabel()` (`HostMode.USER.label` is already `shared-uid`). It is not yet placed in a manifest field. Recorded choice: use the manifest device-facts label when the manifest composer is wired; no key-tier value fits.
- macOS: D-S3-13 (S-M3 hardened launcher not built; same-user injection into the unsigned JVM holding Keychain BYOK keys is a stated limit). The Keys screen copy is not written because the screen is not built.

## Trust-verb model (as implemented in the gate)

1. The caller's request carries a command and arguments. The daemon decides trust-raising from the command and, for `lend` and `advisor`, from `mode`.
2. Unix: needs a `VerifiedTty` in the `CallerIdentity`, which only the (unwritten) handoff can create. Windows socket: never.
3. Residual limit T17(g): a same-uid process that allocates a pty can pass the handoff. This is a stated limit, not a defence.

## Errata

- ERR-S3-DK-1: this package ships the slice above. The remaining acceptance items (1-9 of the package brief) are open; acceptance 6 and 7 hold only vacuously for the gate, because no verb handler or file-export path exists yet.

## Verification

Run on Linux x86_64 in this session: the Gradle commands listed above. Not run: anything on Windows or macOS, any hosted CI, any native-engine or real-process test.
