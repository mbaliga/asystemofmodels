# The mesh CI legs (s3-desktop, stage C): what each runs and what it proves

Workflow: `.github/workflows/desktop-mesh.yml`. Every leg is a hosted, VIRTUALIZED machine: **NOT DEVICE EVIDENCE**. Every artifact is `-UNSIGNED-not-for-release`, kept 7 days. A hosted runner
that never starts (capacity) is `BLOCKED(runner capacity)` with its run URL, never a pass; `merge_evidence.py` fails the run on a missing leg.

| Job | Runner | Installs | Then proves |
|---|---|---|---|
| `e0` | ubuntu-24.04, ubuntu-24.04-arm, windows-2025, windows-11-arm, macos-26, macos-15-intel, (macos-26-intel informational) | nothing (Gradle) | node-core, host and app-ui tests, the S3 screenshots (SYNTHETIC data), the package check on `installDist`, desktop law; Linux also the real-process tty and mesh tests |
| `linux-package` | ubuntu-24.04, ubuntu-24.04-arm | the `.deb` (`dpkg -i`) from the app image; also builds tar.gz, rpm, AppImage, renders the Arch PKGBUILD | `check-package.sh` on every artifact; `check-units.py`; `packaged-node-smoke.py`; `mesh_two_process.py` on the packaged runtime; `c18-netns.py` with the 180 s quiescence capture and the weak-host netns test; uninstall |
| `linux-containers` | ubuntu-24.04 host, `debian:12` and `archlinux` containers (digest-pinned) | `apt install ./x.deb`; `makepkg` then `pacman -U` | smoke, two-process on the packaged runtime, `check-package.sh` on the pkg, uninstall leaves nothing |
| `windows-package` | windows-2025 (x64), windows-11-arm | the per-user MSI (`msiexec /i`, WiX 3) | `smoke-install.ps1` (version, selftest, start with no listener, `--interactive` refused without a console, package check, uninstall); two-process on the packaged runtime |
| `macos-package` | macos-26 (arm64), macos-15-intel, (macos-26-intel informational) | the pkg (`installer`) of the ad-hoc-signed bundle (dmg built too) | `smoke-app.sh` (Info.plist keys, package check, selftest, start with no listener, `--interactive` refused); two-process on the packaged runtime |
| `evidence` | ubuntu-24.04 | | one `evidence.jsonl`, a failed step or a missing leg fails the run |

## The two-process scenario (`desktop/packaging/ci/mesh_two_process.py`), on every OS

Two OS processes of the test-only node (`NodeTestLauncher`, or `WinTestLauncher` / `MacTestLauncher` which inject the file key tier through the constructor and, on Windows, answer the listener gate Open because the
test network is the loopback adapter), each with its own home, state, data and port, driven through their own consoles (`--interactive`, stdin and stdout):
pairing by link and typed code with a WRONG code refused three times (nothing paired), then the right code (two-sided); grants; the lender reaches SERVING with its listener open for lending; three streamed
borrowed requests served by the PEER process (three `PEER` route rows, no prompt text); the lender process killed and the next request answered by the borrower's own engine; the lender restarted (no listener, lending
OFF) and used again; revoke (the revoked peer is not used and no frame is exchanged with it); a BYOK key and a vault passphrase typed through the console, then every file of both homes, every decrypted peer frame and
both nodes' captured output searched: zero hits, with a planted copy found first (the positive control).
The test-only node is never in a package: `check-no-testkit.py` scans every artifact, and the shipped launchers expand no `JAVA_OPTS` or `<APP>_OPTS`.

What the testkit changes compared with a package: the scripted lender engine answers `tokN` and the borrower's fake engine answers `locN` (no llama.cpp model); the interface is loopback; the macOS and Windows file key tiers are
injected. What it keeps: the real `NodeMain` wiring, the real mesh stack over real TLS 1.3 sockets, the real ledger, vault and trace files, the packaged jlink runtime's `java`.

## Linux only (needs root for namespaces, tcpdump and nft; the node itself runs as uid 65534)

- Quiescence: with the mesh enabled and one network confirmed and nothing to do, `tcpdump -i any 'port <mesh port>'` for 180 s captures 0 packets, no mesh-port listener exists, a connect is refused; the same capture sees packets
  when one probe is made (positive control).
- C18: three namespaces (node, `lan`, `other`) on two veth pairs; only the `lan` veth is confirmed; `ss -ltn` shows exactly `10.77.1.1:<port>`; a host on `other` with a route to the confirmed address CAN connect (the exposure is
  printed, IC-1); the owner applies the rule `asom doctor` printed; `other` no longer connects, `lan` still does, `asom doctor` says `rule present`. asom applies nothing.

## What is not here

The llama.cpp-backed borrow and lend with stories15M on a runner, W08 against the packaged node in both roles, the Windows firewall-gate driver (refuse without the rule, refuse a rule lacking `profile=private`, then
start), a Linux dedicated-user (system unit) run end to end, the macOS network-change event from the helper. See `docs/s3/DESKTOP.md`.
