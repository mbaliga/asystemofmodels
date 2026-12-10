# S3 build plan: pairing, the ASOM mesh with cloud members, load balancing, capability manifests (revision 2)

This is a planner session on 2026-12-10. It is read-only: nothing below has been built. Revision 2 fixes the 30 reviewer defects. §12 records what was done about each one.

**Base:** repo HEAD `180abbf`. The isolation pins `lab/LAB_BASE_SHA`, `desktop/DESKTOP_BASE_SHA` and `ubuntu-touch/UT_BASE_SHA` are all `f62820242fa7c4d598a48b79dc7ec1086f767d41`. `ROOT_TEST_BASELINE` is 211 in all three. Revision 1 cited `be666ff`/`622c69b`; two re-pin commits have landed since.

**Entry (OD-4):** S3 starts once the S2 hosted-CI gate is recorded green in `PROGRESS.md`. At `180abbf`, PROGRESS says "S2 is not closed until its hosted CI lanes are green on one head". Builders may draft wave 1 now. The integrator merges nothing from S3 until the S2 gate entry exists.

**Evidence levels** follow ARCHITECTURE §3.2 (E0 to E5, then D). Only a run on a real device closes a device row (AD-10), so every device row below stays **NEEDS-DEVICE-VALIDATION (NDV)**.

## 0. What this planner checked in the repo

| Fact | Result | Consequence |
|---|---|---|
| Lab modules | `json`, `bench-core`, `manifest`, `ledger-model`, `mesh-policy`, `mesh-proto` (real JSSE TLS 1.3), `mesh-router` (PureBreaker, ClaimTracker, `ownReservationsMs`), `mesh-sim` (SC01/04/06/09). Vector families W00–W07p, L01, L02, M01–M06, M08, R01–R06. W08 is a live suite. | Promote by family. Wave 1 takes json, manifest, ledger-model, mesh-policy and mesh-proto. Wave 2 takes mesh-router. From bench-core, only the types and the M04 derivation. |
| `Egress` enum (`core/contract/.../RouteRecord.kt`) | LOCAL, CLOUD, CATALOGUE, DOWNLOAD; KDoc says "Exhaustive — no additions". | `PEER` is added under AD-2. A core test pins the exact member set, so nothing else can grow. |
| `RouteRecord` | `@Serializable data class`. | New fields are annotated `@EncodeDefault(NEVER)` (defect 15). |
| Desktop sink | `JsonlLedgerSink.kt:222` uses `Json { encodeDefaults = true; explicitNulls = true }`. | Without `@EncodeDefault(NEVER)`, every desktop row would gain 24 null keys. With it, v1/S2 rows stay byte-identical in this sink as well. |
| UT sink | `ut-host/FileLedger.kt` writes the lab `LabRouteRecord`, not the contract RouteRecord. | No golden over RouteRecord claims to cover UT. s3-ubuntu-touch moves UT to the contract record. |
| Desktop law (`desktop/tools/check_law.py`) | Line 14/26/173: `Egress.PEER` is banned in every desktop source. Bare print is banned outside NodeEnv.kt. `ALLOWED_DEPS` has rows only for node-core and node. The selftest asserts its patterns equal the lab law's. | s3-mesh-router changes the PEER rule, the pattern-equality rule and adds a `loadgen` row (defects 13, 14). |
| Desktop control | `ControlFrames.kt` enum already has STATUS, WATCH, CHAT, LEND, LAN_CONFIRM(tty), PAIR_CONFIRM(tty), PEERS, LEDGER_EXPORT, BENCH, UNLOCK, SHUTDOWN, RESTORE(tty) and a `requiresTtyConfirmation` flag. `ControlServer` exists but is not started. The JDK's `SO_PEERCRED` (`UnixDomainPrincipal`) gives uid/gid but **no pid**. JNA exists only in `packaging/windows/winplatform`. | The daemon needs JNA on Linux and macOS for the pid, `SCM_RIGHTS` and tty checks (defects 2, 7). |
| Engine | `LlamaLocalEngine`: "Single-flight FIFO generation queue; an LRU of ONE loaded model". `core/inference-api` `LocalEngine` has no queue or occupancy accessor. | s3-mesh-router owns `core/inference-api` for an additive occupancy accessor. The advisor gets a dedicated engine instance (defect 16). |
| Endpoint form | The registry `endpoints` row is `[{addr,port,via,source,lastOkAt}]`. Design §4.3 says "default TCP port 11436". | A configurable node port is within the design, not a contract addition (defect 25). |
| mDNS locate | Design "Parked" row and D12 deferrals list mDNS locate. trust §6.3 makes it OD-3. T18 removes `locSeed`/`locKey` until it is approved. | Locate is **not built in S3** (defect 1). |
| Destination eligibility | trust R41-T-06: HELLO endpoints pass the §6.6 address test before the DIAL intent row (`HelloEndpointEligibilityTest`). | Enforced in MeshDialer for every source (defect 6). |
| T13 / T17 | T13 r3: Linux weak host model needs a doctor nftables rule plus the C18 netns test. On Windows the rule must be scoped to the interface. T17(b) shared-uid label; (e) TTY confirmations; (f) passphrase-wrapped T0 NIK; (h) S-M3 macOS hardened launcher. | All are now in s3-desktop (defects 4, 5, 12). |
| Guards in existing workflows | `apple-models.yml` fails on `WatchConnectivity\|WCSession` in apple/AsomModels and apple/App. | No WatchConnectivity code in S3 (the relay is deferred, defect 10), so no guard is changed. |
| Catalog | `kotlinx-coroutines-test`, `okhttp-mockwebserver`, `ktor-server-test-host` and JUnit 5 params are already present. | s3-mesh-router uses only these plus hand-rolled seeded generators; no new test library (defect 30). |
| Native lib | The Linux engine is built on ubuntu-24.04 (glibc 2.39). | Debian 12 (glibc 2.36) may not load it (OD-S3-11). |
| Local toolchain | JDK, Gradle, Android SDK and Swift 6.1.2 Linux. No Xcode, Qt, Windows or macOS. | Apple, Windows and macOS items are CI-ONLY. |

## 1. Shape of S3

**Pure JVM (new root modules, D23(a)):**
- `:core:manifest`: strict JSON, JCS, DSSE/ES256, `asom.manifest/1`, M04 derivation, and the capability seam S4 will fill.
- `:core:mesh`: identity (`NikSigner` port, a memory-only leaf, file-tier store), wire/trust/pairing (QR + SAS, commit before reveal), TLS 1.3 mutual auth with a pinned verifier, network confirmation and destination eligibility, sessions/presence/lender policy, per-frame ledger rows (fail-closed), and the `MeshNode` facade. **No discovery code**: endpoints come only from QR, HELLO, user entry and last-known addresses.
- `:core:mesh-router`: `plan()`, the estimator, reservations, EEF with a deterministic per-requester tie-break, eviction, failover, AD-14 `AdviceBounds` (including reach monotonicity), `MeshScheduler`, trace/replay, and `MeshPipeline`.
- `:core:inference-api` (existing): additive `occupancy()` accessor.

**Platform adapters:**
- **Desktop node:** Linux headless/KDE, Windows x64/arm64, macOS arm64/x86_64.
- **Android:** `:mesh-android`.
- **Wear OS:** requester only.
- **Ubuntu Touch:** requester only.
- **iPhone/iPad:** `apple/AsomMesh`, requester only.
- **Apple Watch:** gets no mesh role in S3 (OD-S3-12).

**Load balancing:** the requester routes (AD-14).
- Hard filters, then the integer estimator. A node's start time is max(its queue band, this requester's live reservations); finish = start + estimated total.
- Merge per policy. Attempts: at most 3 peer attempts within 6 in total. No hedging. Kicks follow `KickPolicy` plus the breaker.
- An optional local-model advisor may reorder candidates only inside `AdviceBounds`, and may never raise reach.

**Cloud members (OD-9):** exist only on the key-holding node. Keys never cross the mesh, and a peer never relays to the cloud.

## 2. Packages, waves and merge order

| Wave | Key | Scope | Depends on |
|---|---|---|---|
| 1 | `s3-mesh-core` | contract additions, `:core:manifest`, `:core:mesh`, catalog entries, brief §4 rows, S3 DECISIONS rows | – |
| 2 | `s3-mesh-router` | `:core:mesh-router`, `core/inference-api` accessor, `:server`, every build mapping and law set (including the desktop PEER rule and the loadgen row), CLIENT_API | mesh-core |
| 2 | `s3-apple-mesh` | `apple/AsomMesh` Swift requester lane | mesh-core |
| 3 | `s3-desktop` | desktop node mesh on 6 runners | mesh-core, mesh-router |
| 3 | `s3-android-wear` | `:mesh-android`, `:app`, `:wear`, Room migration | mesh-core, mesh-router |
| 4 | `s3-ubuntu-touch` | ut-host requester and the QML Devices page | mesh-core, mesh-router, desktop |
| 4 | `s3-apple-app` | iPhone/iPad requester UI (no watch relay) | apple-mesh, mesh-router, desktop |
| 4 | `s3-fleet` | `asom-loadgen`, `mesh-e2e.yml`, DEVICE_CHECKLIST_S3, install notes | desktop, android-wear, mesh-router |

AD-13 is honoured: the owner's device classes are all in wave 3.

**Ownership** (disjoint within each wave):
- `settings.gradle.kts` and `build.gradle.kts`: waves 1 and 2; `settings.gradle.kts` again for android-wear in wave 3.
- `gradle/libs.versions.toml`: mesh-core (wave 1), android-wear (wave 3).
- `core/inference-api/`: mesh-router.
- `desktop/tools/check_law.py`: mesh-router (wave 2) only.
- `desktop/settings.gradle.kts`: mesh-router (wave 2), fleet (wave 4).
- `desktop/build.gradle.kts`: fleet (wave 4).
- `ubuntu-touch/tools/check_law.py`: mesh-router (wave 2), ubuntu-touch (wave 4).
- `apple/AsomModels/` is owned by **no** S3 package.
- Integrator-owned: the ERRATA files, `*_BASE_SHA`, `ROOT_TEST_BASELINE`, `PROGRESS.md`, `docs/VERIFICATION_MATRIX.md`, `lab/conformance/` and existing workflows.

**Wave-4 merge order:** s3-ubuntu-touch and s3-apple-app first, rebased on any node-core fix-up; s3-fleet last.

## 3. Contract additions

Everything is additive. Ratification is OD-5 unless another decision is named.
- **A1** `X-Asom-Egress` value `peer` (CD-1, D12.0).
- **A2** `X-Asom-Egress` means reach: the furthest class (local < peer < cloud) that received this request's content. The terminal row's `egress` carries the same value (CD-1m, D3). It equals the old value on every v1/S2 path (goldens).
- **A3** `X-Asom-Served-By: peer:<alias>/<model>`, where alias = base32(trunc80(HMAC(localAliasKey, appPairingId ‖ pin))) and model is the requester's offered id (CD-2, D12.1).
- **A4** `/v1/models` entries with `owned_by: "asom-peer"`. Only for models offered by `routeEnabled` peers that are not already listed, and only for apps whose mesh toggle is on (CD-4, D12.2).
- **A5** SSE in-band error event `MESH_STREAM_INTERRUPTED`. No `[DONE]` after it and no new HTTP status (CD-6b, D12.3).
- **A6** `X-Asom-Failover` is emitted for the first time (roadmap v2 name), with values `peer-unavailable` and `peer-lost` only (CD-FO, D12.4).
- **A7** `LEDGER_UNAVAILABLE` (503, server_error), returned only when a peer attempt's intent row cannot be made durable and no local candidate remains. Mesh paths only (D5).
- **A8** Body handling:
  - The router reads `max_tokens` and `max_completion_tokens`.
  - Peer attempts forward only the T16 allow-list; dropped field names go in `droppedFields`.
  - Provider pass-through is unchanged (CD-BH1/2, D11).
- **A9** `Egress.PEER` (CD-12), plus 24 nullable `RouteRecord` and ledger fields, each `@EncodeDefault(NEVER)` so v1/S2 rows serialize byte-identically under every configured `Json`:
  - CD-14: `requestId`, `attemptId`, `phase`, `attemptIndex`, `reach`, `terminal`, `servedClass`;
  - CD-15: `peerNode`, `peerAlias`, `peerPath`, `meshKind`, `bytesIn`, `meshCode`, `destAddr`, `addrSource`, `routeReason`, `routeDetail`, `droppedFields`, `overheadBytes`, `overheadBasis`;
  - `sessionId` (D34(a));
  - `failover`, `adviceCode`, `adviceDetail` (AD-14).

  Status 0 means intent (CD-16). Export gains these keys when non-null (CD-17).
- **A10** `callerPkg` forms: `peer:<nodeTag>`, `local-uid:<user>`, `local-sid:<sid>(acl)`, `self-ui:ut|ios` (CD-19, D25), and `asom:advisor`. `self-ui:watch` is withdrawn with the relay.
- **A11** *Withdrawn.* Revision 1's `MeshKind.LOCATE` is not added (defect 1).
- **A12** `docs/CLIENT_API.md`: CD-DOC1 (egress is an open set; anything other than `local` means content left the device) and CD-DOC2 (the `peer:` Served-By form).

**Not added:**
- endpoints, request headers or AIDL methods;
- discovery `Capabilities` fields;
- `X-Asom-Node`, the `own-devices` policy, `NO_ELIGIBLE_NODE`;
- an all-attempts-failed code (OD-S3-5);
- any mDNS service, `locSeed` or `locKey`.

**Peer plane** (Amendment 3):
- `asom-mesh/1` on TCP, default port 11436 (configurable per node; endpoints already carry `port`);
- frames per design §4.3; scopes `infer`/`state`/`manifest` per pair and per direction; the closed peer codes;
- `asom.state/1` and the `st` digest; the manifest container;
- the new desktop control commands (§4.7, a D23 transparency item).

**Platform declarations:**
- Android: `CAMERA` with `uses-feature required=false`. No `ACCESS_LOCAL_NETWORK`; targetSdk stays 35.
- iOS: `NSCameraUsageDescription` and `NSLocalNetworkUsageDescription`. No `NSBonjourServices`.
- macOS desktop bundle: `NSLocalNetworkUsageDescription`.
- Windows: the firewall rule is printed, never applied.

**Dependencies:**
- New: `zxing-core` (Android, desktop, UT), CameraX (Android), JNA on the Linux and macOS desktop node (same coordinates as winplatform), `swift-certificates` and `swift-asn1` (Apple).
- No Conscrypt artifact, no JmDNS, no new test libraries.

## 4. Normative routing and security additions for builders

All new constants are **PROVISIONAL** and ratified under D43 (OD-S3-9).

### 4.1 Reservations (defect 21)
- **Live reservation.** At placement the requester reserves `estTotalMs` on the chosen node (SELF, a peer or a cloud provider). It is held at full value, with **no decay**, until that attempt's outcome (INFER_END, error, cancel, kick), and is then released to 0. ARCHITECTURE line 163 holds.
- **Lost outcome.** If the outcome is never observed (session lost without INFER_END, or the attempt deadline passes), the reservation becomes residue `r0` at time `tLost`. It decays as `r0 × max(0, 1 − (now − tLost)/coolDownMs)`, with coolDownMs 30 000. `idle` means `now − tLost` and nothing else.
- **Queue term:** E3 = max(the peer's queue-band start, the sum of this requester's live reservations plus residue on that node).
- **Cloud:** a provider takes 4 concurrent attempts before its E3 grows.

### 4.2 Lender admission and cross-requester herding (defect 22)
- **Admission.** The lender serves single-flight FIFO with round-robin per requester. It replies `PEER_BUSY` (with `estStartMs`) when estStart > min(the offer's deadline, `lenderAdmitMaxWaitMs`).
  - `lenderAdmitMaxWaitMs` = 15 000 for interactive and 120 000 for batch.
  - This makes spill happen well before the 60 s deadline.
- **Per-requester tie-break.** All candidates whose estimated finish lies within the band `max(500 ms, best × tieBandPermille/1000)` (tieBandPermille 100) are ordered by `HMAC-SHA256(requesterTieKey, candidateKey)`.
  - `requesterTieKey` = SHA-256("asom-tie/1" ‖ own NIK pin). It is deterministic, part of the snapshot and replayable, and it differs between requesters.
  - It applies only between candidates of the same reach class, so it never raises reach.
  - The lab conformance families R01–R06 run with `tieBandPermille = 0`, the lab configuration. A new family R15 pins the band.

### 4.3 Spill
- `interactiveDeadlineMs` is 60 000; batch is 600 000.
- Under `auto`, a sovereign candidate whose estimated finish is past the deadline is unusable, so the cloud goes ahead of it when the app may use the cloud.

### 4.4 Kick (deterministic)
- **k1:** time to first token > max(2 × estimate, 8 000 ms) before the first token → CANCEL, re-place once (only before headers commit), kick the lender.
- **k2:** a non-stream attempt with ≥ 32 tokens decoding below 40% of its estimate → CANCEL, re-place once, kick.
- **k3:** a stream after its first byte is never re-placed; it is kicked afterwards if it ended below the ratio.
- **k4:** failures go through the breaker.
- Back-off: 5 min, doubled per repeat, capped at 60 min, then an offer-only half-open probe. Rows record `EVICTED_TTFT` or `EVICTED_SLOW`.

### 4.5 AD-14 advice (defects 3, 16)
- `AdviceState` lives in the snapshot (TTL 60 s), so `plan()` stays pure.
- `AdviceBounds` rules:
  - **(1)** reorder only candidates already in the plan, within one merge block;
  - **(2)** estimated finish ≤ best × 1.25 and ≤ the deadline;
  - **(3)** never revive a breaker-cooling, kicked, backed-off, EXPIRED-probe or cap-limited candidate;
  - **(4)** never add or advance cloud for a cloud-banned, `X-Asom-Fallback` or `local-only` request;
  - **(5)** accept a kick only with ≥ 1 own observation in 10 min, at most one per peer per 5 min;
  - **(6) reach monotonicity:** the advised first choice, and every candidate moved ahead of a lower-reach one, must have reach class (local < peer < cloud) ≤ the deterministic top candidate's. Advice may never move content further than the deterministic plan would.
- The advisor sees no prompt text, app identity or alias. Its output must match `^PREFER [A-H](,[A-H]){0,7}( KICK ([A-H](,[A-H]){0,3}|NONE))?$`; anything else is `rejected-invalid`.
- `adviceCode` ∈ {none, followed, partly-followed, clamped, rejected-invalid, stale, timeout, unavailable}. `adviceDetail` names the rules applied.
- **Engine.** The advisor runs on a dedicated `LocalEngine` instance (the `AdvisorEngine` port), never on the serving engine's queue.
  - If the platform cannot host a second engine handle within the RAM guard, the advisor is off and logs `unavailable`.
  - No evict/reload of the served model ever happens for advice.
- No advisor means the deterministic loop alone.

### 4.6 Network confirmation and address eligibility (defects 4, 5, 6, 23)
- **Confirmation binds an interface, not an address.** It records the OS adapter identity, its OS-classified kind (WIFI or ETHERNET for LAN; OVERLAY only for a user-selected tunnel) and a network fingerprint. `EligibleAddresses` is every current private address of a confirmed interface whose fingerprint matches, so an address change within the same network rebinds without reconfirming.
- **Linux fingerprint:** SHA-256(kind ‖ default-gateway IPv4 ‖ gateway MAC or "none"). A MAC appearing for the same gateway IP is a refinement, not a change. With no default route: SHA-256(kind ‖ IPv4 subnet ‖ "no-gw"). Vectors: W09-fingerprint.
- **Windows fingerprint:** (adapter LUID, `NetworkGuid` from `IP_ADAPTER_ADDRESSES_LH`). The listener also requires the NLM category to be Private.
- **macOS fingerprint:** (primary service ID, router IPv4, router MAC) read by asom-mac-helper. The helper's network-change notification closes the listener until the fingerprint matches again or the owner reconfirms.
- **Android fingerprint:** SHA-256(iface ‖ gateway ‖ DNS). This is weak (it collides on most consumer routers), so Android additionally requires a one-tap reconfirm whenever the `Network` handle changes. "Lend while charging" pauses until then.
- **Any fingerprint change** closes the listener until reconfirmed.
- **Destination eligibility.** Before the DIAL intent row, MeshDialer applies the trust §6.6 address test to every candidate endpoint from every source (QR, HELLO, user, last-known): RFC 1918, link-local, `fc00::/7`, `fe80::/10`, and `100.64.0.0/10` only via the user-selected overlay interface. Never public, wildcard, multicast, IPv4-mapped or cellular; loopback only under the test-only policy. It also requires `authorizeOutbound == Allow`, then checks the local address after connect and before TLS.
- **Linux weak host model (T13 r3, C18):**
  - `asom doctor` prints an nftables rule that drops TCP to the mesh port except on confirmed interfaces, and checks for it read-only.
  - The Devices/status view shows "weak-host exposure: rule absent".
  - A CI network-namespace test proves both the exposure and the rule's effect.
  - The IC-1 documentation line is kept.
- **Windows rule (printed, never applied):**
  `netsh advfirewall firewall add rule name="asom mesh <port>" dir=in action=allow protocol=TCP localport=<port> remoteip=localsubnet profile=private interfacetype=<lan|wireless>`.
  The listener starts only after a read-only check finds a rule with exactly those scopes for its port.

### 4.7 Desktop control-socket trust (defects 2, 7, 8, 26)
- **Trust-raising verbs:** mesh-enable, lan-confirm, pair-show, pair-join, pair-confirm, peer-grant, peer-restore, manifest-share, lend-enable, advisor-on, keys-add, unlock.
- **Linux and macOS.** These verbs require a **tty handoff**:
  1. The CLI passes its controlling-terminal fd over `SCM_RIGHTS`.
  2. The daemon gets the caller pid (Linux `SO_PEERCRED` ucred via JNA; macOS `LOCAL_PEERPID`).
  3. It verifies that the fd is a character-device tty whose `st_rdev` equals the caller's controlling tty (Linux `/proc/<pid>/stat` tty_nr; macOS `proc_pidinfo` `e_tdev`).
  4. The daemon then reads the y/N answer, the typed SAS, the key or the passphrase **itself** from that fd, with echo off.

  Consequences:
  - Secrets never travel as socket frames, and a non-interactive caller gets FORBIDDEN.
  - The residual limit is T17(g): a same-uid process that allocates a pty.
  - This also works in dedicated-user mode (T17(a)), because the daemon writes its own vault.
- **Windows.** The socket refuses trust-raising verbs with FORBIDDEN ("use the desktop app"). They exist only in-process: in the Compose app hosting MeshService, or in `asom-node --interactive` reading its own real console. This is a stated limit, because the ACL-only identity is weaker.
- **Exports.** `ledger-export`, `trace-export` and `route-log` stream chunked frames to the CLI, which writes as the caller's uid with O_CREAT|O_EXCL|O_NOFOLLOW and mode 0600. The daemon never opens a caller-named path. MeshTrace lives only in the daemon's state dir (0600).

### 4.8 Desktop identity (defect 12)
- The TLS leaf key is **memory-only** on desktops: regenerated at each node start (validity ≤ 14 days) and signed by the NIK. Android keeps the leaf in Keystore and Apple keeps it in the Keychain (T9).
- User-mode nodes self-report the `shared-uid` label (T17(b), (g)).
- On Linux the T0 NIK may optionally be passphrase-wrapped (T17(f)) and unlocked with `asom unlock`. "Serve while logged out" leaves it unwrapped.
- macOS: the S-M3 hardened launcher is not built in S3. Same-user injection into the unsigned JVM holding Keychain BYOK keys is a stated limit (D-S3-13).

### 4.9 Divisible work
`MeshScheduler` is a library for the loadgen's batch mode and for S4. It is not wired to `/v1/embeddings`, because RC-8 is not approved.

## 5. Capability manifest seam (S4 fills it)

**The signed manifest.**
- `asom.manifest/1` is signed with the NIK and shared only after a view-first approval of that exact body for that peer (Amendment 3 (iii)).
- `BenchSource` port:
  - in S3, `S2VerifyBenchSource` produces an `asom.bench/1` block if M04 can derive from the S2 verify run (methodologyId `asom-s2-verify/1`); otherwise the manifest has `results: []`;
  - in S4, the standard-plan source outranks it.

**Priors on the requester.**
- `PriorOrigin` ∈ {DECLARED, ENGINE_VERIFY, BENCH}.
- `DeclaredClassPriors` are requester-side only.
- `ClaimTracker` (M08): observations replace priors; UNVERIFIED claims are capped at 1 in 4.

**Live state.** Banded `asom.state/1` flows only to peers holding the `state` scope.

## 6. Platform matrix

| Platform | Role | NIK tier | Leaf | Pairing role | Endpoint sources | Cloud members | CI ceiling |
|---|---|---|---|---|---|---|---|
| Linux headless Debian, Arch KDE | requester + lender | file 0600 (T0), optional passphrase wrap; `shared-uid` in user mode | memory | D (terminal QR/URI), S (paste) | QR, HELLO, user, last-known | yes (OD-S3-2) | E5 |
| Windows x64/arm64 | requester + lender | CNG user scope | memory | D/S; trust verbs in-process only | same | DPAPI | E5 |
| macOS arm64/x86_64 | requester + lender | Secure Enclave via helper, or file | memory | D/S | same | Keychain, S-M3 limit | E5; arm64 may BLOCK |
| Android phones | requester + lender | StrongBox/TEE | Keystore | D (QR, FLAG_SECURE), S (CameraX/paste) | same | yes | E3 |
| Wear OS | requester only | TEE | Keystore | D | same | no | E3 |
| iPhone/iPad | requester only (D17) | Secure Enclave/Keychain | Keychain | S (scan/paste) | same | no | E3 SIMULATOR |
| Apple Watch | none in S3 (OD-S3-12) | – | – | – | – | – | – |
| Ubuntu Touch | requester only, focused | file 0600 | memory | D (QR, WIFI or ETHERNET) | same | no | E2 + E5 aarch64 VIRTUALIZED |

## 7. Multi-node proof on hosted CI (E5)

### 7.1 `mesh-e2e.yml` linux-fleet (ubuntu-24.04)

**Images.** Built in a stage with network access, from bases pinned by digest:
- A: `debian:13`, with `apt-get install ./asom_*.deb`.
- B: `archlinux:base`, tarball.
- C: `ubuntu:24.04`, tarball.
- D: `ubuntu:24.04`, tarball, engine threads = 1 (slow).
- E: the labelled testkit slow lender.

Each image is committed, then attached to `docker network create --internal --ipv6=false` 172.30.0.0/24. That network has no outside egress and no default route, so the no-gw fingerprint applies.

**Launch.** Each node runs from its installed jars, started by the CI command line with the node testkit appended to the classpath. The package launchers have no such hook. Labelled test-only, this gives:
- the decrypted **frame tap** (a per-node JSONL of peer frames after decryption);
- A's provider override to a mock OpenAI-compatible provider on A's loopback.

**Run.**
1. Mesh enable and LAN confirm on eth0 via the real CLI under a pty.
2. Full-mesh pairing A–D plus A–E with typed SAS; one wrong-SAS attempt must be refused.
3. Grants and manifest share; lending on B–E.
4. A gets a dummy key.
5. The advisor runs on A on a dedicated engine with SmolLM2-360M (sha-verified); stories15M is served everywhere.
6. MeshTrace on A and B.
7. 10 min of `builtin:sustained` load from A and B (≥ 600 requests).
8. Chaos:
   - kill C mid-stream at 3 min, restart at 5 min;
   - at 6 min, change B's IP within the subnet (disconnect/connect `--ip`). B's next HELLO to A carries the new endpoint, and A uses B again;
   - A revokes D at 8 min.
9. Then 3 min idle.

**Checks** (each a printed PASS/FAIL line):
- ledger joins and L-L14, L-L16–L-L18, agreed by two independent checkers;
- replay mismatches = 0 on A and B;
- spread: no node > 70% of placed attempts during contention with ≥ 3 usable lenders;
- C shows interruption or failover, then is reused after rejoin;
- B is reused after the IP change;
- E is kicked, then probed;
- D gets 0 attempts after the revoke, and its next frame is refused;
- the cloud is used only by A, with 0 cloud rows on B–D;
- **key leak:**
  - (i) the dummy key appears in A's mock-provider log (positive control: proves the grep works);
  - (ii) it appears in 0 frame-tap records on every node;
  - (iii) it appears in 0 files of B–E;
  - (iv) it appears in 0 ledger, trace or log files on A.
- **advice:** ≥ 20 non-`none` advice codes, and no advised placement violates rules (1)–(6);
- **pcap**, with BPF `(ip and (tcp or udp))` on the bridge (ARP, ND, MLD and IGMP are excluded by the filter, stated):
  - only TCP between node addresses on their mesh ports;
  - 0 UDP 5353;
  - 0 TCP/UDP packets in the idle window.

  **The bridge pcap proves flow shape only.** Content claims come from the frame tap.
- **debian12-probe** (informational): `apt-get install ./asom_*.deb` on `debian:12`. It records the dependency resolution result and the engine `ldd`/load result separately.

### 7.2 Other E5 jobs
- **windows-2025 / macos-26 (fallback macos-15-intel):** 3 node processes on the runner's private IPv4 with node ports 11436–11438.
  - On Windows the CI adds one printed-form rule per port as admin (labelled); each node's read-only gate finds its own rule.
- **Cross-stack on one runner:**
  - JSSE ↔ platform Conscrypt on the Android emulator, via emulator console `redir` to the guest's confirmed address. The host lender advertises 10.0.2.2.
  - JSSE ↔ Network.framework on the iOS simulator (macOS runner en0 RFC1918 address).
  - aarch64 ut-host ↔ desktop node (Ethernet; the UT rule admits WIFI or ETHERNET).
- **Desktop Linux C18 netns test** (in desktop-mesh): proves the weak-host exposure and the nft rule's effect.
- Hosted runners cannot reach each other, so cross-OS pairing between machines is device-only (D-S3-5).

## 8. Owner decisions and deviations

### 8.1 Truly blocking (acting default applied)
- **OD-5** (existing): ratify Amendment 3, D8 LAN direct, D3, D12.0–D12.6, D5(b), D23(a), D34(a). Blocks S3 device closure.
- **OD-S3-1** (D25(a), IC-4(b)): `asom-node` starts the owner control socket, with identity and trust verbs per §4.7.
  - Acting: approve. Blocks the desktop CLI, loadgen and their device rows.
- **OD-S3-2** (OD-7 part B, IC-8 for desktops): desktops hold BYOK keys.
  - Storage: macOS Keychain ThisDeviceOnly (with the S-M3 limit), Windows DPAPI user scope (in-process entry only), Linux passphrase-wrapped file (weaker).
  - Keys are entered only via the in-process Keys screen or the §4.7 tty handoff, never as socket frames.
  - Acting: approve for desktops; iOS stays keyless. Blocks desktop cloud members.

### 8.2 Not blocking (acting defaults)
- **OD-S3-3** mDNS paired-locate is **not built in S3**. It is a parked feature (design OD-3, D12 deferral, T18). It needs its own owner ruling before any later step builds it.
  - Then locKey is derived only after approval, and LOCATE gets a durable intent row before the first multicast packet of each window, failing closed.
  - S3 address churn is handled by HELLO, last-known and user entry.
- **OD-S3-4** `LEDGER_UNAVAILABLE` on mesh paths only.
- **OD-S3-5** D42(b): no new code.
- **OD-S3-6** AD-14 bounds per §4.5, including rule (6), with a dedicated advisor engine.
- **OD-S3-7** Android lending: the lend screen in PF mode, or opt-in while charging (requires "serve while locked", T9 cost stated). targetSdk 35.
- **OD-S3-8** D45: every OS binds confirmation to a network fingerprint (§4.6).
  - Android's fingerprint is weak, hence reconfirm on every new Network.
  - The Windows rule is profile=private plus interfacetype.
- **OD-S3-9** The D43 constants, D44, and the new PROVISIONAL constants (§4.1, §4.2).
- **OD-S3-10** D17 iOS user-ordered providers.
- **OD-S3-11** Owner facts: the Debian version (glibc ≥ 2.39 runs the S2 lib; CI tests debian:13, debian:12 is probed) and the Surface architecture (both builds ship).
- **OD-S3-12** Apple Watch relay **deferred**. WCSession may route through Apple's servers when the phone and watch are not directly connected, and the public API cannot tell. That would be an unledgerable, non-permitted egress. OD-12 also makes the watch the iPhone's own UI, not a peer.
  - Acting: no relay in S3. The watch keeps its S2 behaviour.
  - Owner ruling needed before any relay.

### 8.3 Deviations
- **D-S3-1** Promoted code proves equality with the lab by passing the same `lab/conformance` vectors in place.
- **D-S3-2** *Withdrawn* (locKey derivation; locate not built).
- **D-S3-3** `MeshPipeline` lives in `:core:mesh-router`.
- **D-S3-4** Android uses the platform Conscrypt provider.
- **D-S3-5** Each hosted multi-node test runs on one runner.
- **D-S3-6** Test-only loopback exists only in JVM testkits (sentinel plus flag) and in the Swift test target (an `internal` initializer via `@testable import`). Every shipped artifact (jars, packages, APKs, release Swift builds) is checked for its absence. The Android APKs need no loopback at all (emulator `redir`).
- **D-S3-7** Manifests before S4 carry either an S2-verify block or no results.
- **D-S3-8** *Withdrawn* (`MeshKind.LOCATE`).
- **D-S3-9** `X-Asom-Failover` is first emitted in S3 with the two mesh values.
- **D-S3-10** The desktop leaf key is memory-only.
- **D-S3-11** Testkit options:
  - `--advertise host:port` publishes an address other than the bind (e.g. 10.0.2.2 for the emulator);
  - `--sas <code>` or `--sas-stdin` lets the D role compare a typed SAS;
  - `--port`.
  - The node port is a node config value, default 11436, not a contract item.
- **D-S3-12** Per-requester HMAC tie-break and lender admission threshold (§4.2).
- **D-S3-13** macOS S-M3 hardened launcher not built; stated limit.
- **D-S3-14** Windows trust-raising verbs are in-process only.

## 9. Integrator steps (no package does these)

**Re-pins.** Each follows the S2 pattern: three `*_BASE_SHA` files, an ERRATA row each, `ROOT_TEST_BASELINE`, and the `isolation.sh` output in PROGRESS.
- **R1** after s3-mesh-core.
- **R2** after s3-mesh-router (`core/` including `core/inference-api`, `server/`, root settings, `engine/settings.gradle.kts`).
- **R3** after s3-android-wear. In the same change, add `mesh-android` to PROTECTED in all three `isolation.py`.

**Other steps:**
- Lab vectors: activate W00-100..104 and W01b-reach under the OD-5 acting rulings, bump `lab/conformance/VERSION`, run `xcheck.py`, add a lab ERRATA row.
- Add the 8 new workflows to `desktop/tools/check_workflows.py` DEFAULT and to `cleanup-artifacts.yml`.
- Commit this file as `docs/design/program/S3_PLAN.md` and the package JSON as `S3_PACKAGES.json`.
- Merge evidence with `tools/evidence/matrix.py` and write the PROGRESS gate entries with run URLs.
- Amendment 3 invariant texts wait for the owner.
- Enforce the wave-4 order. Route node-core defects from fleet into a fix-up.
- Re-run the S1/S2 workflows unedited on every merge.
- No WatchConnectivity guard change is needed in S3.

## 10. S3 gate

**CI:** all 8 new workflows green on one head.
- desktop-mesh on all 6 runners. A macOS arm64 capacity cancel is BLOCKED(runner capacity) with its URL.
- android-mesh E3 with W08 on platform Conscrypt.
- apple-mesh-app E3.
- mesh-e2e linux-fleet passes every §7.1 line.
- W08 on JDK 17 and 21.
- `./gradlew jvmTest` ≥ the new baseline.

**Device (DV-S3; NDV until run):** `docs/DEVICE_CHECKLIST_S3.md` covers:
- QR + SAS pairing across Mac, Windows, both Arch machines, Debian and the phones; a wrong SAS is refused;
- spread; the key-holder-only cloud;
- kill, lid close and unplug failover; rejoin after DHCP renewal (no locate); revoke;
- pcap and 30-min quiescence;
- the joined ledger report;
- advisor on versus off;
- Linux nft doctor; Windows profile/interface rule; Android reconfirm after a reconnect.

## 11. Risks
- macOS arm64 capacity: macos-15-intel is the fallback for JVM lanes; the iOS simulator has no fallback.
- macOS Local Network prompts for an unsigned JVM are unverified. S-M3 is absent.
- Windows needs an admin rule.
- The Android emulator `redir` to the confirmed guest address may not reach the virtual Wi-Fi namespace. If so, the result is BLOCKED(emulator networking) with evidence, never a loopback workaround.
- Debian 12 glibc.
- Without locate, a lender whose DHCP address changes is unreachable until it dials out (HELLO) or the owner re-enters the address.
- Hosted runners are VMs.
- Advisor quality: invalid advice is recorded, never trusted.
- Residual herding beyond the tie-break band.
- JNA is new on the Linux and macOS node.
- Three protected-path re-pins.

## 12. Reviewer defects: disposition

Every defect was checked against the repo or the design text. All 30 are accepted.

| # | Verified by | Fix |
|---|---|---|
| 1 | Design "Parked" row, D12 deferrals, trust §6.3/T18 | Locate removed from S3 (OD-S3-3; A11, D-S3-2, D-S3-8 withdrawn). The fail-closed LOCATE rule is recorded for when it is approved. |
| 2 | T17(e); `ControlFrames.kt` flag | §4.7 tty handoff with pid and tty_nr check; Windows in-process only; raw-socket FORBIDDEN test |
| 3 | §4 rule (2) | Rule (6) reach monotonicity; R12 vectors for local→peer and peer→cloud |
| 4 | T13 r3 | §4.6 fingerprints for every OS; netsh profile=private + interfacetype; Android reconfirm |
| 5 | T13 r3, C18 | doctor nft rule plus the netns CI test |
| 6 | R41-T-06 | Dialer eligibility for every source before the DIAL row |
| 7 | T17(a); `UNLOCK` already in the enum | tty-fd handoff; the daemon writes its own vault; passphrase and socket captures added to the greps |
| 8 | – | Streamed export; the CLI writes with O_EXCL/NOFOLLOW; trace kept in the state dir |
| 9 | trust §3.5 | No loopback in the APKs (emulator `redir`); apk_policy testkit-absence check |
| 10 | OD-12 | Relay deferred (OD-S3-12) |
| 11, 27 | – | Frame tap, mock-log positive control, BPF filter, pcap = shape only; no mDNS so 5353 = 0 |
| 12 | T17(b,f,g,h) | §4.8 |
| 13 | `check_law.py` lines 14, 26, 173 | s3-mesh-router changes the PEER rule; core test pins the enum set |
| 14 | `ALLOWED_DEPS` | loadgen row and print rule pre-added in wave 2; fleet declares `:core:mesh-router` |
| 15 | `JsonlLedgerSink.kt:222`; UT `LabRouteRecord` | `@EncodeDefault(NEVER)`; desktop sink golden; UT claim dropped |
| 16 | `LlamaLocalEngine` LRU-1; `LocalEngine` interface | `core/inference-api` occupancy accessor (s3-mesh-router); dedicated advisor engine; ≥ 20 non-`none` codes |
| 17, 18 | – | `redir`; `--advertise 10.0.2.2` |
| 19 | – | en0 RFC1918 first; Swift `@testable` internal policy with a release guard |
| 20 | – | `--sas` / `--sas-stdin` |
| 21 | ARCHITECTURE line 163 | §4.1 |
| 22 | – | §4.2 and the R15 vectors |
| 23 | – | §4.6 interface binding, no-gw fingerprint, W09 vectors |
| 24 | – | WIFI or ETHERNET; SourceHygiene statement |
| 25 | Endpoints carry `port` | Configurable node port; per-port rules |
| 26 | – | Test socket dir the second uid can traverse |
| 28 | – | `apt-get install ./…deb` |
| 29 | – | AsomModels removed from apple-app ownership and placed on its never-edit list |
| 30 | Catalog already has coroutines-test, mockwebserver, ktor test host | No new test libraries |
