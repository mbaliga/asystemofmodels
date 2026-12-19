# APPLE_MESH: s3-apple-mesh (the Swift requester lane of asom-mesh/1)

`apple/AsomMesh` is the Swift **requester** for iPhone, iPad and the Mac: `asom-mesh/1` from the S side only, the S pairing role, the pinned peer-chain verifier,
the Network.framework TLS 1.3 client, the NIK in the Secure Enclave or the Keychain, the ledger rows, and thin routing (D17). It never listens, never lends and has no
discovery (no `NWBrowser`, no `locSeed`, no `locKey`: OD-S3-3). It is a separate Swift package (`apple/AsomMesh/Package.swift`); `apple/Package.swift`, `apple/App`,
`apple/AsomModels` and `apple/AsomEngine` are untouched, and `s3-apple-app` links `AsomMeshClient` and `AsomMeshTransport` from it.

**CI status: CI not yet run.** `.github/workflows/apple-mesh.yml` is written and parsed as YAML; no hosted run has happened. Everything under Verification ran on this builder
(Linux x86_64, Swift 6.1.2, JDK 21 for the JVM lines). No macOS, Xcode, simulator or device was available: every Apple-only item below is **CI-ONLY** (compiled and run, if at
all, by the hosted macOS job) and **unverified here**. Nothing in this package is device evidence, and nothing is signed: artefacts are `-UNSIGNED-not-for-release`.

## Targets

| Target | Platforms | Contents | Evidence in this session |
|---|---|---|---|
| `AsomMeshCore` | portable (Linux and Apple), no Foundation in the wire layer | `Wire` (frame codec W06, typed messages, strict JSON/JCS/base64 copied from `apple/Sources/AsomJSON` into this package so the two packages stay independent), `Net/AddressPolicy` (trust 6.6), `Pairing` (`QrUri`, `PairCrypto`, `PairMessages`, `SFsm`, `PairingSession`), `Trust` (`Pin`, `PeerChainVerifier`, `PeerRegistry`, `FileRegistryStore`, `Issuer`, `CertTemplates`), `Ledger` (`RouteRow`, `Discipline`, `JsonlSink`), `Session` (`RequesterSession`, `EndpointBook`), `Routing` (`ProviderOrder`, `FailoverRun`, T15 and T16 normalisers) | built and tested on Linux |
| `AsomMeshClient` | portable | `MeshClient`: `pair(uri:)`, the SAS, `approve()`, `providers()`, `reorder`, `revoke`, `chat(request)`; the `PeerDialer` port | built and tested on Linux against an in-memory lender |
| `AsomMeshTransport` | Apple only (`#if canImport(Network)`, empty on Linux) | `NetworkPeerDialer` (NWConnection, TLS 1.3 min and max, verify block), `AppleMesh.makeClient` | **CI-ONLY**: syntax-parsed on Linux, never type-checked |
| `AsomMeshIdentity` | Apple only | `AppleNik` (Secure Enclave key, else a Keychain key; `WhenUnlockedThisDeviceOnly`, not synchronizable), `AppleLeaf` (leaf key and identity in the Keychain, T9), `AppleSecrets` | **CI-ONLY**: syntax-parsed on Linux, never type-checked |
| `AsomMeshConformance`, `asom-mesh-lines` | portable | the lab vector runner (reads `lab/conformance` and the W10 file in place through `#filePath`) and its `lines`/`check` CLI | built and run on Linux |

Dependencies, pinned **exact** and each more than 14 days old on 2026-12-10 (dates are the tags' commit dates, read from a bare clone):

| Package | Version | Date | Note |
|---|---|---|---|
| swift-certificates | 1.21.2 | 2026-11-20 | `X509`; used by the tests as an independent parse of the certificates this lane issues |
| swift-asn1 | 1.7.5 | 2026-11-20 | `SwiftASN1`; the DER parser under `Trust/Der.swift` |
| swift-crypto | `3.15.1 ..< 5.0.0`, resolved 4.5.2 | 2026-09-01 | our own targets use it on Linux only (`#if canImport(CryptoKit)`); swift-certificates depends on it on every platform |

`Package.resolved` is committed. No telemetry, analytics or crash-reporting dependency exists (a guard greps for the usual SDK imports).

## Design

**The verify block (SecTrust is never the verifier).** `NetworkPeerDialer` sets `sec_protocol_options_set_verify_block`. The block copies the presented chain as DER, reads the
negotiated ALPN, and calls `PeerChainVerifier.verify(chain:mode:...)` and nothing else. The mode is `expectPaired(pin)` for a borrow and `expectPairing(pin from the QR)` for a
ceremony. `SecTrust` is not evaluated, no anchor is set, the system roots are not consulted (guard: no `SecTrustEvaluate*`, no `SecTrustSet*`, no `sec_trust_copy_ref`).
The verifier is the port of `trust.md` 3.2: chain is exactly `[leaf, node]`; node is a self-issued CA with `pathLen` 0 and `keyCertSign` only; leaf is a non-CA with
`digitalSignature` and both EKUs; issuer, subjectKeyId and authorityKeyId tie the two; both signatures verify under the node key; the leaf lifetime is at most 14 days and
one hour and the clock is within 2 hours; the TEST-ONLY keys are refused; then the pin is compared in constant time and the registry decides (PAIRED, SUSPENDED, REVOKED,
absent, corrupt and unreadable each have their own typed rejection). Every rejection reaches the peer as the same TLS alert; the code is for the ledger and the vectors.

**TLS profile (T2).** TLS 1.3 only (min = max), mutual (this node always presents `[leaf, node]` through `sec_identity_create_with_certificates`), ALPN `asom-mesh/1`
checked inside the verify block and again from the ready connection's metadata, session resumption off, tickets off, false start off, no 0-RTT (the client never sends early
data), and no SNI: the peer is dialled by IP literal, RFC 6066 forbids a literal address as a server name, and a `server_name` in the metadata is a refusal. Cellular is
prohibited on the connection's parameters. `peerPath` (`lan` or `overlay`) is read from the connected interface and never guessed; any other interface is refused with
`local-network-denied`. The dial budget is 1.5 s on a LAN path and 3 s on an overlay path, and the HELLO_ACK has its own 3 s.

**The requester session** (`RequesterSession`) is a pure state machine over a `PeerConnection`, so the code that runs over Network.framework on a device is the code the Linux tests
run over an in-memory lender. Fail-closed law (design 8.4, FC-1..FC-5): the DIAL intent row is durable before the connect; a control frame's row is durable before the frame
leaves and before a reply to a received frame leaves (a failure closes the session and sends nothing more, not even a GOAWAY); an attempt's intent row is durable before any
byte of it leaves, and if it is not, nothing is sent and **no further candidate is tried** (`LedgerUnavailable`); the outcome row is written when the attempt ends with the frame
bytes summed per direction; a session that closes with attempts open writes `599 PEER_UNREACHABLE` for each before the `SESSION` close row. Timers: HELLO_ACK 3 s, a silent
attempt is cancelled at its own `deadlineMs`, a first token later than 8 s after the body left is given up (`CANCEL superseded`, `firstTokenLate`), a cancelled attempt that
does not end within 30 s means a wedged lender and closes the session, an unanswered STATE_REQ fails as lost after 30 s. Four concurrent streams per peer.

**Peer text never reaches a header, a row or the UI (T15).** A received `ERROR` is reduced to its closed code (an unknown code is stored as `UNKNOWN` and handled as
`PROTOCOL_ERROR`); `servedModel` in ACCEPT and HEAD must byte-equal the model id this requester offered, otherwise the attempt ends `PROTOCOL_ERROR` and the session closes; the
`X-Asom-Served-By` model is always the offered id; names are NFC-normalised, control and bidi characters stripped, 32 code points at most, and always labelled "(self-reported)".

**The peer-body normaliser (T16).** Only `model` (rewritten to the offered id), `messages`, `stream`, `max_tokens`, `max_completion_tokens`, `temperature`, `top_p`, `stop`
and `seed` leave; `response_format` and `tools` leave only if the peer's engine declares support (this lane declares none, so such a request has no eligible provider);
`user`, `metadata`, `safety_identifier`, `prompt_cache_key`, `store` and anything unknown are dropped, their names returned for the attempt row. Values pass through byte for byte.

**Pairing as S** (`SFsm`, `PairingSession`; the R3 profile of R4-T-10 only). S commits to `nonce_S` before D chooses `nonce_D` (`PAIR_HELLO.nonceS` is the commitment, the proof
binds it), shows the six digits, and opens its nonce only with its own approval (never with a decline). D's approval is the code typed from S's screen, so S never types and D shows
no code. The transcript is computed locally from the two pins TLS presented and the two nonces, never read from a message. The registry row is written only after both approvals
and a `PAIR_COMMIT` whose transcript equals S's own; the acknowledgement leaves only after the row is durable. S grants D nothing (`inboundScopes` is `[]`: this lane never serves)
and routing to D is enabled by `MeshClient` when the person approves. A received `locSeed` is dropped like any unknown member (there is none in S3).

**D17: thin routing.** The owner orders the providers (`ProviderOrder`: `reorder`, `move`, `add`, `remove`). There is no scoring router and no tokenizer. Candidates are the ordered
peers whose registry row is PAIRED with routing enabled, that are not cooling down, and whose body the normaliser can forward. Failover (`FailoverRun`): on a decline, a lost
peer or a first token later than 8 s, to the next provider; at most **3** peer attempts per request; **no hedging** (one attempt outstanding); never after the app has received a
byte of the answer (that is `streamInterrupted`, reported in-band, and is never spliced onto another peer). `X-Asom-Failover` is `peer-unavailable` when the earlier peer declined or
never had the content, `peer-lost` when it had the content and was lost or too slow. A decline cools the peer down for its `retryAfterMs` (5 s to 10 min); a late first token backs
it off 5 minutes, doubled per repeat, capped at 60 minutes. Dialling happens only in the foreground (`foreground()`), only for a reason (a pairing the person started, a request the
app made), and `MeshClient` has no timer that dials.

**The address policy.** Every endpoint source (QR, HELLO announcement, user, last known) goes through `DestinationEligibility.check` before the DIAL intent row: RFC 1918, link-local,
`fc00::/7`, `fe80::/10`, and `100.64.0.0/10` only through the user-selected overlay interface; never public, wildcard, multicast, broadcast, IPv4-mapped, zoned or DNS names.
**Production has no loopback allowance.** `AddressPolicy.mesh` is the only public policy, there is no public initializer, and the loopback-permitting policy is
`AddressPolicy.meshPlusLoopbackForTests()`, `internal`, reachable only from a test target through `@testable import AsomMeshCore`. The release build is not compiled for testing
(`swift build -c release` without `-enable-testing`): a `@testable import` of the release module is refused by the compiler with "module 'AsomMeshCore' was not compiled for testing"
(a CI step and a local run, below), and a guard proves no non-test source mentions the factory.

**Ledger.** `RouteRow` is the A9 row (13 v1 columns, 20 mesh columns, `sessionId`; every column present, null when unset; JCS bytes; 34 members). `JsonlSink` appends one line,
`fsync`s (`F_FULLFSYNC` on Apple) before it returns, creates the file 0600 and tightens an existing one, refuses a symbolic link or a non-regular file, truncates a torn tail on open,
rolls a failed append back, and poisons itself if the rollback fails. Overhead is always `ESTIMATED` (RFC 8446 minimum of 22 bytes per record plus 8,192 handshake bytes per session):
Network.framework exposes no TLS records, so this lane never claims `MEASURED`.

## Not built, not run, and deviations (stated plainly)

- **W07 requester subset: BUILT (review fix).** `AsomMeshCore/Routing/LiveState.swift` holds the receiver's strict-but-tolerant `StateParser` (unknown and presence members are never stored), the normal
  form, `ProducerStrict`, and `Staleness` (FRESH/WARM/STALE/EXPIRED, the STALE pessimistic substitution; the peer's wall clock is not an input). A received STATE is now a typed `StateDoc`
  (`StateResult.ok(StateDoc)`). `AsomMeshConformance/W07.swift` runs `stateParse`, `producerCheck`, `staleness`, `skew` (policy/W07-live-state.json) and `wireStateDecode`, `wireStateProducer`
  (wire/W07-state-frames.json); the lender's STATE builder (`stateBuild`, `wireStateBuild`, 12 vectors) is NOT implemented: this lane never lends.
- **NOT IMPLEMENTED (vector kinds, each listed with its reason in `apple/AsomMesh/ci/not-implemented.txt`, 108 vectors of the 1,052 the JVM lane prints, 96 of them listed below and the 12 W07 builder vectors above):** W04 `fsm` machine D (68: this lane
  never displays a QR) and profile `r0` (17: the first-built machines, never selected by a host), W06 `helloDecision` (6: the server's decision), L02 vectors that need the lender's behaviour
  for the requester's rows (2), the request-level terminal rows (1, the router's) and the listener's `INBOUND_REFUSED` counter (1), and 1 W04 vector that needs the loopback policy (it runs in the
  test target, where `@testable` is available, and passes there).
- **DV-1 (verifier parser).** The brief says "the pinned verifier on swift-certificates". The verifier is written on swift-asn1's DER parser plus the strict template profile of the Kotlin
  verifier, because its rejections are specific (a duplicate extension, an explicit DEFAULT FALSE, a non-minimal key-usage bit string, an exact code per case) and `X509.Certificate` decodes into a
  validated model that does not preserve those distinctions. swift-certificates is used by the tests as an independent parse and signature check of every certificate this lane issues.
- **DV-2 (W08 client role).** `W08ServerMain` is a self-contained suite: its hostile servers accept only its own honest node, so a Swift client cannot be pointed at it. The client-role cases
  that the verifier decides (wrong chain, missing chain, CA leaf, P-384, RSA, SHA-1, expired leaf, leaf signed by another NIK, unpaired, revoked, suspended) are W05 chain vectors and pass.
  The live hostile-server cases (an honest chain with another pin, TLS 1.2 only, wrong ALPN, plain TCP) are in `TestkitIntegrationTests.testHostileServersAreRefusedByTheDialer`, with a
  test-only `NWListener` that lives in the test target; they are **CI-ONLY**.
- **DV-3 (the macOS lender address).** The brief says to bind the testkit lender to en0 when it is RFC 1918. The testkit's `JvmInterfaceProvider` classifies every non-Linux interface `OTHER`
  (MESH_CORE.md), so the lender cannot confirm or bind en0 on macOS: the integration job runs the lender with `--loopback` and the Swift side uses the `@testable` loopback policy, labelled
  "testkit loopback, test-only". The test ALWAYS runs the lender with `--loopback` (it never starts one without it and never uses the production policy on macOS); it only probes en0 and writes what it found, and that loopback ran,
  to `$ASOM_IT_REPORT`. A dial to 127.0.0.1 runs over `lo0`, which Network.framework reports as `.loopback`: `NetworkPeerDialer` maps that to the LAN path only when `policy.allowsLoopback`, which only the
  `@testable` test factory sets, so production dialling is unchanged. Once `ASOM_TESTKIT_DIR` is set, a lender that prints no QR line FAILS the test (`LenderStartFailure`), and the workflow step fails if the
  integration log reports any skipped test or fewer than 4 passed test cases. The hostile-server test asserts the expected code per case (`pin-mismatch` for an honest chain with another pin, `not-tls` for TLS 1.2
  only, wrong ALPN and plain TCP). Still CI-ONLY: none of this has run on macOS.
- **DV-4 (L02).** Only the requester's rows ("A") are compared; the lender's ("B") are not produced. The lender simulation, the trace laws L-L1..L-L16 and the TLS-record model were not ported.
  Rows are checked against the CONTRACT_S3 table by this lane's own tests instead.
- **DV-5 (package placement and platforms).** `apple/AsomMesh` is its own package with macOS 14 and iOS 17, as the brief says; `apple/Package.swift` declares macOS 15, so the two packages are not linked.
- **NOT BUILT:** MANIFEST request and verification (`manifest` scope is not requested, a received MANIFEST frame is a protocol error), the mesh manifest and benchmark signer, the router
  (R01-R06, M08: not on iOS), any lender or listener, discovery, an iPad lender, a watch relay.

## Errata (found while porting; nothing under `lab/`, `core/` or `ERRATA.md` was edited)

1. `MESH_CORE.md` implies a testkit lender can bind a LAN interface; on macOS and Windows it cannot (see DV-3). The macOS E5 job is therefore loopback-only until `InterfaceProvider` has a macOS
   implementation (the Mac node's own, s3-desktop work), and the RFC 1918 path of the Swift dialer is exercised only by unit tests and the vectors.
2. swift-certificates depends on swift-crypto on every platform, so "swift-crypto on Linux only" is true of this package's targets, not of the resolved graph.
3. The `HELLO` of a pure requester is not specified: this lane sends an empty feature set and no endpoints (it cannot be reached, so it announces nothing).
4. `RouteRow.costEst` is always null on this lane's rows (peer rows carry no cost), so the one v1 double never has to be rendered; the terminal row with a cost is the router's.

## Verification

Run on this builder (Linux x86_64, Swift 6.1.2, JDK 21 from the image, Gradle through the Maven mirror). Nothing ran on macOS, in a simulator or on a device.

### `swift test --package-path apple/AsomMesh` (three consecutive runs gave the same count)

```
Test Suite 'FamilyTests'                    Executed 6 tests, with 0 failures
Test Suite 'IdentityAndNormaliserTests'     Executed 16 tests, with 0 failures
Test Suite 'LiveStateTests'                  Executed 3 tests, with 0 failures
Test Suite 'LedgerAndPolicyTests'           Executed 14 tests, with 0 failures
Test Suite 'MeshClientTests'                Executed 15 tests, with 0 failures
Test Suite 'PairingSessionTests'            Executed 10 tests, with 0 failures
Test Suite 'ProviderOrderTests'             Executed 19 tests, with 0 failures
Test Suite 'RequesterSessionTests'          Executed 26 tests, with 0 failures
Executed 110 tests, with 1 test skipped and 0 failures      (the skipped one is TestkitIntegrationTests: it needs macOS and the JVM testkit)
```

### Families, read in place from `lab/conformance` and the W10 fixture (`asom-mesh-lines check`, the loopback vectors run in the test target)

```
family W04: 444 vectors, 359 pass, 0 fail, 85 not-implemented, oracle: self      (358 in the CLI; 1 more in the test target, the loopback one)
family W05: 185 vectors, 185 pass, 0 fail, 0 not-implemented, oracle: self
family W06: 284 vectors, 278 pass, 0 fail, 6 not-implemented, oracle: self
family W07: 114 vectors, 102 pass, 0 fail, 12 not-implemented, oracle: self       (requester subset; the 12 are the lender's STATE builder)
family W10: 39 vectors, 39 pass, 0 fail, 0 not-implemented, oracle: self          (37 in the CLI; the 2 loopback ones in the test target)
family L02: 25 vectors, 21 pass, 0 fail, 4 not-implemented, oracle: self          (requester rows only)
```
Evidence label: LAB, `oracle: self`. This lane was written from the Kotlin lane's behaviour and the same vectors: **cross-lane agreement is not independence**, and no oracle tag was changed.

### The lane diff (JVM runner `lines W04,W05,W06,W07,L02` against `asom-mesh-lines lines`)

```
vectors: jvm=1052 swift=944 agree=944 disagree=0 (known 0) jvm-only=108 (not implemented 108)
```
`apple/ci/lane_diff.py` exits 0 with no `PROBLEM` line and an empty known-disagreements file. The 108 are the not-implemented list above.

### Guards (`apple/AsomMesh/ci/guards.sh`)

```
guard ok: SecTrust is never the verifier (no SecTrustEvaluate*, no SecTrust anchors, no sec_trust_copy_ref)
guard ok: no NWListener: this lane never listens
guard ok: no NWBrowser: no discovery, no locKey (OD-S3-3)
guard ok: no locSeed or locKey
guard ok: no telemetry or analytics SDK
guard ok: no listening socket calls (bind, listen, socket)
guard ok: no non-test source references the loopback initializer
guard ok: the loopback factory is one internal static func
guard ok: AddressPolicy has no public loopback initializer
guard ok: Network.framework is imported only by AsomMeshTransport
guard ok: three packages (swift-certificates, swift-asn1, swift-crypto)
```

### The release build has no loopback path

`swift build -c release -v` completed (151 s) with 0 occurrences of `-enable-testing` in the log. Then, against the release module and the debug module:

```
release: error: module 'AsomMeshCore' was not compiled for testing        (the @testable import of the loopback factory is refused)
debug:   (typechecks)
```

### Mutation checks (one source line changed, `swift test`, restored)

Killed (at least one failing test): the verifier skipping its signature check, the production policy allowing loopback, the attempt intent row not written, four peer attempts instead of
three, a decline carrying the opening of the commitment, the transcript accepted from the message, `servedModel` unchecked, the version rule inverted, the frame decoder skipping the stream
rule. **Survived:** "the ledger file is created 0644": an equivalent mutant, because the open path tightens a file that is not 0600 to 0600 afterwards (the test of a pre-existing 0644 file passes
for that reason).

### Not run (stated, not claimed)

Everything on macOS: `AsomMeshTransport`, `AsomMeshIdentity`, `AppleMesh.makeClient` (never type-checked; syntax only, parsed with `swiftc -parse` after removing the `#if` lines), the Secure Enclave
and Keychain paths, Network.framework TLS, the pairing and borrowing integration against the JVM testkit (pair with a typed SAS, a wrong code refused, 5 borrows streamed and not, kill and
failover, revoke, joins on attemptId), the hostile live servers, the macOS lane diff, and `swift test` with CryptoKit; hosted CI altogether; the `xcodebuild` iOS-simulator build; any device.

## CI triage 2026-12-12 (run 48992318468 and apple-mesh macos job)

- macOS keychain: a macOS process without a keychain-access-groups entitlement (swift test, the CI integration run) gets errSecMissingEntitlement (-34018) from `SecItemAdd`
  when the item sets `kSecAttrAccessible` or `kSecAttrSynchronizable`. `NetworkPeerDialer` maps any identity failure to the closed DIAL code "refused", so four integration tests
  failed as `dialFailed("refused")`. On macOS the session leaf is now added to the default file keychain (local to the Mac, never iCloud-synced) without those two attributes;
  iOS is unchanged. `testTheLeafIdentityCanBeMintedInTheRunnersKeychain` reports the OSStatus itself. Not run here (no macOS): CI-only evidence.
- iOS simulator unit step: AsomMobile and AsomMobileTests both linked the AsomMesh products, so Xcode 26.6 built them and swift-certificates/swift-crypto as dynamic PackageProduct
  frameworks and the X509 framework link failed on a Crypto framework that was never produced. The test bundle now links no AsomMesh product (modules arrive re-exported by
  AsomMobile). The root cause inside Xcode is not established from the log; this removes the two-consumer graph that the successful generic-device build does not have.
- device-build: the arm64 linker adds an ad-hoc "linker-signed" signature even with CODE_SIGNING_ALLOWED=NO, so the check for "not signed at all" was wrong; it now accepts an
  ad-hoc signature with no Authority, no TeamIdentifier and no sealed resources, and uploads the codesign output.

## CI triage 2026-12-18 (run with job 155171793922, macos E0 and E5)

- The 2026-12-12 change (drop `kSecAttrAccessible`/`kSecAttrSynchronizable` on macOS and use the default file keychain) did not clear -34018: `AppleIdentity.swift:171`, the `SecItemAdd` of the
  leaf SecKey, still answered errSecMissingEntitlement with a throwaway unlocked default keychain in place. The four `dialFailed("refused")` failures are the same identity failure seen
  through the dialer (which maps any identity failure to the closed code "refused"); `testHostileServersAreRefusedByTheDialer` and `testTheLeafIdentityCanBeMintedInTheRunnersKeychain`
  show the raw status. NOT established: why the default-keychain add is still routed to the data-protection keychain on macos-26 (no probe existed).
- Change: a labelled TEST/CI keychain tier (`KeychainTier.ciFileKeychain`), selected only by `ASOM_MESH_KEYCHAIN_TIER=ci-file-keychain` + `ASOM_MESH_KEYCHAIN_PATH` (set by the macos job
  after it creates the throwaway keychain; macOS only; the app never sets them). It adds to that one named file keychain (`kSecUseKeychain`, `kSecUseDataProtectionKeychain: false`) and
  searches only it. Production (`KeychainTier.platform`) is unchanged. `KeychainDiagnostics.probe` (printed by the leaf test on failure) records the OSStatus of each add variant.
- Not run: anything on macOS; the new code was only parsed (`swiftc -parse`) on Linux. If the explicit-keychain add still answers -34018, the probe output in the integration log decides the next step.
