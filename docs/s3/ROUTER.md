# ROUTER: s3-mesh-router (wave 2)

`:core:mesh-router` is the mesh router promoted from `lab/mesh-router`, plus load balancing: reservations and earliest-estimated-finish (EEF) placement across this device,
paired peers and this node's own cloud members, a deterministic per-requester tie-break, kicks and failover, AD-14 bounded advice (with reach monotonicity) on a dedicated
advisor engine, trace and replay, `MeshScheduler`, and `MeshPipeline`. With it: the additive `EngineOccupancy` accessor in `:core:inference-api`, the `:server`
integration, the build mappings and the static laws.

**CI status: CI not yet run.** `.github/workflows/s3-mesh-router.yml` is written and parsed as YAML locally (and passes `desktop/tools/check_workflows.py`); none of its
hosted runs (ubuntu-24.04 JDK 17/21, windows-2025) has happened. Everything under Verification ran on this builder (Linux x86_64, JDK 21, Gradle 8.14.3).
Nothing here is device evidence. Output that a simulator printed is labelled SIMULATED - NOT DEVICE EVIDENCE, `oracle: self`.

**Isolation.** Edits to `core/`, `server/`, `settings.gradle.kts`, `build.gradle.kts` and `engine/settings.gradle.kts` make `lab/tools/isolation.sh` check 4 (lab, desktop and
UT isolation against the pinned base) FAIL until the integrator's re-pin R2. That is expected and is not worked around. Not touched: `PROGRESS.md`, `*_BASE_SHA`,
`ROOT_TEST_BASELINE`, `ERRATA.md`, `CLAUDE.md`, anything else under `lab/`, `desktop/`, `ubuntu-touch/`, `engine/` or `app/`.

## Module map

| Piece | Where | Notes |
|---|---|---|
| Engine occupancy | `core/inference-api` `LocalEngine.occupancy(): EngineOccupancy(queued, running, loadedModelId, estQueueMs)`, default `(0, false, null, null)` | additive; `NoopEngine` and every existing implementation compile unchanged (`EngineOccupancyTest`) |
| The promoted router | `core/mesh-router` package `xyz.mdhv.asom.meshrouter` | filters F01-F16, estimator E0-E12, scorer S1-S6, merge, reasons, `PureBreaker`, `ClaimTracker` (M08), the 1-in-4 cap, STALE/EXPIRED, `Failover`: a copy with a package rename (`lab.router` to `meshrouter`, `lab.json` to `manifest.json`, `lab.policy` to `mesh.policy`, `lab.ledger` to `mesh.ledger`). The lab modules are untouched and still build in `lab/` |
| Snapshot | `SnapshotBuilder.freeze`, `CloudAdapter` | design 7.9: frozen views plus a throwaway v1 `Router` per plan (`CloudAdapter`, unchanged). Reservations, SELF queue, tie key and advice are frozen in; `plan()` sees values only |
| Reservations | `ReservationBook`, `SelfQueue` | 4.1 below |
| Tie-break | `TieBreak` (in `Merge.order`) | 4.2 below |
| Kick | `KickPolicy` (k1-k4), `KickBook` | back-off 5 min doubling to 60 min, then an offer-only probe |
| Advice | `AdviceBounds`, `AdviceState`, `Advisor`, `LocalModelAdvisor`, `AdvisorEngine`, `AdviceTrigger`, `Bands` | rules (1) to (6) |
| Trace | `MeshTrace`, `TraceSink` (`FileTraceSink` mode 0600 in the node's state dir, `MemoryTraceSink`), `Replay.verify`, `Canon` | no API takes an arbitrary path |
| Scheduler | `MeshScheduler` | library; not wired to `/v1/embeddings` (RC-8 is not approved) |
| Priors | `PriorSources` | verified manifest rows (`PriorOrigin` ENGINE_VERIFY or BENCH), the SELF S2 verify run, `DeclaredClassPriors` |
| Pipeline | `MeshPipeline`, ports in `Ports.kt`, `MeshNodePeerExecutor` (the `PeerExecutor` over a real `MeshNode`), `PeerBody` (T16), `PeerAlias` | ports: `LocalExecutor`, `PeerExecutor`, `CloudExecutor`, `MeshLedgerSink` (the `:core:mesh` one), `AppMeshPolicy`, `Clock` (the `:core:mesh` one) |
| Server | `server/.../MeshBridge.kt` (`MeshRuntime`, `CloudExecutorImpl`, local executor, the response writer); `AsomServerConfig.meshRuntime` (default null) | no new endpoint; 127.0.0.1 only |
| Vectors | `core/mesh-router/src/test/resources/conformance/router/R10..R15`, `tools/gen_s3.py`, `tools/ref_s3.py` | oracle `self`; `ref_s3.py` is an independent Python reading; `ref.py` and `worlds.py` are the lab's copied unchanged |

### 4.1 Reservations

`reserve(attemptId, node, ms, deadlineAt)` at placement; held at its FULL value with no decay until the attempt's outcome (`release`); a lost outcome (`lost`, or the
deadline passed) becomes residue `r0` at `tLost` and reads `floor(r0 * max(0, coolDownMs - (now - tLost)) / coolDownMs)`, `coolDownMs` 30 000. A live attempt past its
deadline is read as lost at its deadline without mutating the book, so a read is a pure function of the book and `now`. `E3 = max(queue-band start, live + residue)` (the
existing `ownReservationsMs`). Cloud: `E3(provider) = 0` below `cloudConcurrency` (4) live attempts, else `ceil((live - 4 + 1) * mean(live) / 4)`.

### 4.2 Tie-break

Candidates whose estimated finish is within `max(500 ms, best * tieBandPermille / 1000)` (100) are ordered by `HMAC-SHA256(requesterTieKey, nodeId "/" fileSha256)`,
`requesterTieKey = SHA-256("asom-tie/1" || own NIK pin)`, carried in the snapshot as lower-case hex. The group is the LEADING run of one sovereign block that has one tier (so
one reach class), one usability, one probe state and, for `cheapest` and `best-reasoning`, one primary key. The tie-break therefore never reorders across a reach class
(property test: the sequence of tiers of the plan is the same with and without the key). With no key in the snapshot, or `tieBandPermille` 0, the plan is exactly the lab plan.

## Readings and errata found while building (each is a deviation the integrator should rule on)

1. **A placement reserves the attempt's own work, not its whole estimated total.** S3_PLAN 4.1 and ARCHITECTURE line 163 say "reserve `estTotalMs`". But `estTotalMs`
   already contains the wait E3 that earlier reservations caused, so reserving it charges a node with k queued attempts `k(k+1)/2` times the work, and `auto` sends
   everything to SELF once the peers' time to first token passes the 20 s gate. Measured before the fix: 15 of 18 requests on SELF. The pipeline reserves
   `estTotalMs - E3` (`MeshPipeline.reserveMs`); `ref_s3.py` and the R10 vectors say the same. Reserving the whole total is a one-line change if the owner reads 4.1 literally.
2. **The 20 s time-to-first-token gate of `usable` still applies under a 600 s batch deadline.** 4.3 changes the deadline of the finish gate (interactive 60 000, batch
   600 000) and `MeshConfig.deadlineFor` does that; the lab's `ttft <= maxTtftMs` conjunct of F-usable is unchanged, so a peer with a queue over 20 s is unusable for a batch
   request too (R13-006). SELF is never gated (D9).
3. **The requester queues its own attempts per lender.** The lender declines `PEER_BUSY` when `inflight >= maxConcurrent` (design 7.4 row 7; `maxConcurrent` is 1), so a burst
   of concurrent placements on one lender was answered with a decline for every attempt but one (measured: 9 of 12 attempts declined, 15 of 18 requests failed over to SELF).
   `MeshPipeline` holds a per-lender semaphore of `maxConcurrent` permits (FIFO, counted against the request's deadline), which is the single-flight FIFO that E3 already prices.
4. **A non-stream request never commits.** Only a stream commits its headers at its first body byte; a non-stream attempt that fails after bytes arrived may still fail over
   (found when a kicked non-stream attempt was reported as an interrupted stream).
5. **`cheapest`, `best-reasoning` and `local-only` are the lab's merges** (R03, 37 vectors pass): `local-only` is SELF only, the others rank sovereign candidates by their
   policy key and keep v1's cloud order; `X-Asom-Fallback` is the v1 cloud plan only. The work item's "= [SELF]" was read as "SELF is the only local candidate".
6. **Advice code on rows.** `adviceCode` and `adviceDetail` are on the terminal row and on every attempt row the pipeline writes (cloud intent and outcome). A PEER attempt's
   own intent and outcome rows are written by the session in `:core:mesh` (`OfferSpec` has no advice field), so they carry none: R2 item below.
7. **Kicks on the row.** The attempt's outcome row is the session's too; the pipeline records the eviction on the request's terminal row, `routeDetail = "EVICTED_TTFT:<node tag>"`
   (`;`-joined), and in the trace. A kick is never accepted from the advisor for the plan of the same request (rule 6 would otherwise let a kick raise reach); it applies to later placements.
8. **The offer-only probe is a pipeline step** (RP-2, `plan.probeIndex`): `PeerExecutor.probe` sends an offer and cancels on accept; an answered probe clears the kick and moves the
   candidate to the front (its score already beat the first non-probe usable candidate); an unanswered one doubles the back-off. It is its own attempt (own id and index, counted in the 3-peer and 6-attempt limits).
9. **D42(b)** (OD-S3-5, no new code): `ALL_PROVIDERS_COOLING` (503) when the plan had cloud attempts and every one failed; otherwise HTTP 502, an envelope with no `code`, and
   `meshCode` `all-attempts-failed` or `deadline` on the terminal row. `THERMAL_HOLD` (not in the frozen enum) maps to `ALL_PROVIDERS_COOLING`.
10. **Advice grammar details.** A letter is the attempt's index in the deterministic plan (A to H; a letter beyond the plan, or a repeated letter, is `rejected-invalid`). The detail
    is `m=<model>;want=<letters>[|kick:<letters>];applied=<letters>[|kick:<accepted>];why=<rules or none>`. Cloud attempts never move (v1's cloud order is kept) and nothing moves
    across a block (sovereign usable, sovereign unusable, cloud).
11. The legacy `/v1/completions` shim and `/v1/embeddings` stay on the S2 path in `:server` even for a mesh-on app (the shim would need a stream translation; embeddings are RC-8).

## For the integrator (R2)

- **core/inference-api (additive):** `data class EngineOccupancy` and `LocalEngine.occupancy()` with a default. `LlamaLocalEngine` (`engine/jni`, not owned here) should override it from
  its single FIFO queue and its LRU of ONE model (`queued`, `running`, `loadedModelId`, `estQueueMs`). Until it does, a consumer wraps the engine in a queue-counting decorator
  (s3-desktop's `QueueCountingEngine` if `engine/` stays unowned).
- **core/routing:** no change, no new accessor: `CooldownRegistry.snapshot()` and `LatencyTracker.snapshot()` already exist and are what `MeshBridge.frozenCloud` reads. The v1 `Router` is unchanged and its tests are green.
- **core/mesh (not owned here):** `OfferSpec` (or the session's attempt rows) needs `adviceCode` and `adviceDetail` so that a peer attempt's own rows carry them (reading 6).
- **Build files:** root `settings.gradle.kts` includes `:core:mesh-router`; root `build.gradle.kts` `jvmTest` adds `:core:mesh-router:test`; `server/build.gradle.kts` depends on `:core:mesh-router`
  (so `:app` now bundles the mesh classes through `:server`; `:app:assembleDebug` was built, see below); `lab`, `desktop`, `ubuntu-touch/jvm` and `engine` settings map `:core:manifest`,
  `:core:mesh`, `:core:mesh-router`.
- **Laws:** `desktop/tools/check_law.py` allows `Egress.PEER` and bans declaring `Egress` or one of its members (the frozen-member guarantee is `EgressMemberSetTest` in core), has the
  `loadgen` row `{:node-core, :core:mesh-router, :core:contract}` (the module is s3-desktop's; its build file does not exist yet, so the row is checked when it does), admits exactly one
  injected-stream file per launcher (`NodeEnv.kt` in `node-core`, `LoadgenEnv.kt` in `loadgen`) and no socket API at all in `loadgen`; its selftest compares every shared pattern
  with the lab's (not the PEER rule) and has a mutant that proves the comparison is live. `lab/tools/check_law.py` lets only `:conformance-runner` depend on the promoted modules;
  the PEER ban stays in the lab. `ubuntu-touch/tools/check_law.py` lets `ut-host` depend on `:core:mesh`, `:core:mesh-router`, `:core:manifest`, keeps the no-listener-no-dial rule
  with the message "network code lives only in :core:mesh, behind MeshNode", and gained a `--selftest`.
- **Lab activations.** The lab vectors R01-R06 and M08 are read in place from `lab/conformance` and pass through `:core:mesh-router` (433 normative vectors, below). At `tieBandPermille` 0
  (the lab configuration) there is NO diff against any of them. No lab file was edited. The following tests are RED in `lab/` and `ubuntu-touch/jvm`; they are red because s3-mesh-core
  (wave 1) added to the frozen v1 contract (Egress `peer`, header `X-Asom-Failover`, error code `LEDGER_UNAVAILABLE`) and these tests still pin the v1 sets. They are NOT caused by this
  package (`core/contract` is not touched here; I did not run them at the base commit, so this is by inspection of the assertions), they are not in an owned path, and they are NOT hidden:
  `ConformanceSuiteTest` W00-001, W00-002, W00-003, W00-004, `NegativeControlsTest.flippingAWireConstantFailsW00`, `RecordProjectionTest.theFrozenV1EgressEnumIsUntouchedAndTheLabEnumIsSeparate`
  (lab), and `Utc04ErrorsTest.everyUiErrorCodeIsTheV1EnumPlusThreeUiOnlyValues` (UT, its UI error list lacks `LEDGER_UNAVAILABLE`). The workflow's `builds` job names exactly these (`builds_summary.py KNOWN_RED`)
  and fails on any other red test, and on a listed one turning green without the list being updated.

## Verification (this builder; E0 only; no device)

Bare JDK (`ANDROID_HOME` unset): `./gradlew jvmTest --stacktrace` BUILD SUCCESSFUL.

```
core/contract          tests=29 failures=0
core/catalogue         tests=49 failures=0
core/routing           tests=59 failures=0
core/inference-api     tests=11 failures=0
core/manifest          tests=142 failures=0
core/mesh              tests=580 failures=0
core/mesh-router       tests=155 failures=0
server                 tests=88 failures=0
jvmTest total: 1113 tests, 0 failures
shippedJarHasNoTestkit: mesh.jar has 698 entries, 0 testkit/FrameTap/sentinel
```

`python3 core/mesh-router/tools/family_lines.py --require-all` (exit 0), the family lines:

```
family R01: 98 vectors, 98 pass, 0 fail, oracle: self=98
family R02: 54 vectors, 54 pass, 0 fail, oracle: self=54
family R03: 37 vectors, 37 pass, 0 fail, oracle: self=37
family R04: 28 vectors, 28 pass, 0 fail, oracle: self=28
family R05: 44 vectors, 44 pass, 0 fail, oracle: self=44
family R06: 68 vectors, 68 pass, 0 fail, oracle: self=68
family M08: 104 vectors, 104 pass, 0 fail, oracle: self=104
router families R01-R06 + M08: 433 normative vectors, all pass
family R10: 35 vectors, 35 pass, 0 fail, oracle: self      (floor 30)
family R11: 26 vectors, 26 pass, 0 fail, oracle: self      (floor 20)
family R12: 62 vectors, 62 pass, 0 fail, oracle: self      (floor 45)
family R13: 24 vectors, 24 pass, 0 fail, oracle: self      (floor 20)
family R14: 22 vectors, 22 pass, 0 fail, oracle: self      (floor 15)
family R15: 23 vectors, 23 pass, 0 fail, oracle: self      (floor 20)
```

The Python cross-check (`python3 -I core/mesh-router/tools/ref_s3.py check`, exit 0): `R10: 35 ... R15: 23 vectors recomputed by ref_s3.py`, `ref_s3 check: 192 vectors, 0 differences`; every R12 order is
also re-checked against the six rules by an independent pairwise function. `python3 -I core/mesh-router/tools/gen_s3.py` reproduces the committed vector files byte for byte.
In the generator, key numbers are typed by hand and asserted equal to the Python's value; three of my hand-typed numbers were wrong and the assertion caught them (the Python was right each time).

Seeded property tests (100 seeds x 100 applicable worlds each, `SplittableRandom` and `WorldGen`, no new test library):

```
determinism seeds: 1..100 cases: 10000 violations: 0
peer-order-independence seeds: 1..100 cases: 10000 violations: 0
advice-bounds seeds: 1..100 cases: 10000 violations: 0      (rules 1-6; first choice never of a higher reach class; every inverted pair checked)
tie-break-reach seeds: 1..100 cases: 10000 violations: 0
reservations seeds: 1..100 cases: 10000 violations: 0
RL1 (R04 vectors through MeshRouter) iterations: 112 violations: 0     (the R04 oracle; RL2-RL12, RL18 lines are in the CI log)
replay equality: 6 placements replayed, 0 mismatches   (a changed snapshot and a swapped or edited line are each detected)
```

In-JVM 3-node real-TLS test (three real `MeshNode`s over loopback TLS 1.3, real pairing with a typed SAS; 10 tests, all pass). Printed by the run:

```
3-node TLS burst: served by {67t3raqdelpm56c7=5, self=8, xtbcrmyle2ilyxyi=5} of 18 ..., max share 44%
two requesters, equal snapshots: [4ygqrmikwupaeb3e, jvtxuahvafwe7iw6] (l1=jvtxuahvafwe7iw6, l2=4ygqrmikwupaeb3e) after 1 redraws of the second identity
interruption: committed=true interrupted=true chunks=2 status=502 egress=peer
advisor, in bounds: code=followed detail=m=adv;want=B;applied=BAC;why=none
advisor, hostile (promote the cloud): code=partly-followed detail=m=adv;want=CBA;applied=BAC;why=r4-cloud egress=peer
```

Also asserted in that class: failover with `X-Asom-Failover: peer-unavailable` after a lender is gone; a kicked lender is re-placed, left alone during its back-off, then offered a probe, accepts, and
serves again (the lender's engine open count shows it was not asked during the back-off); revoke routes around the revoked lender; two nodes paired one way and enabled the other way are requester
and lender at once; saturation sends the work to the cloud and the lender is not asked; a keyless node never reaches a provider; the advisor's engine is a distinct instance and the serving engine's
`loadedModelId` and call count never change. (The second requester's identity is random per run, so the test draws until its tie key picks the other lender; the draw count is printed.)

SIMULATED - NOT DEVICE EVIDENCE. oracle: self. EEF vs round-robin, p95 over 300 requests, 3 single-flight lenders (decode 24, 12, 6 tok/s), real `MeshRouter` and `ReservationBook`, seeded arrivals
and service jitter: EEF p95 better in 15 of 15 runs (for example gap 3000 ms seed 1: 35 769 ms against 644 658 ms; gap 4000 ms seed 1: 17 414 ms against 405 725 ms). The two lower-gap settings are overloaded on purpose.

S2 goldens: `:server:test` is 88 tests with 0 failures with `meshRuntime` null (every pre-existing server test, plus `MeshServerTest`: the S2 row of an app whose toggle is off equals the S2 row of a
server with no runtime, field for field, with every S3 field null). Pipeline level: with the mesh off the records are the executors' v1 records byte for byte (`PipelineTest`).

Law checks, all exit 0: `lab/tools/check_law.py --selftest` (17 mutants, 3 clean controls, plus the promoted-module rule) and `check_law.py`; `desktop/tools/check_law.py --selftest`
(25 mutants caught, 3 clean controls, `Egress.PEER` allowed, loadgen row and print/net rules proved, shared patterns equal the lab's) and `check_law.py`; `ubuntu-touch/tools/check_law.py --selftest`
(11 host-network mutants) and `check_law.py`; `desktop/tools/check_workflows.py`.

The separate builds with the new mappings (`builds_summary.py --allow-known`):

```
lab: tests=3244 failures=6 skipped=7          (6 known-red, listed above)
desktop: tests=247 failures=0 skipped=0
ubuntu-touch/jvm: tests=73 failures=1 skipped=0   (1 known-red, listed above)
engine: tests=36 failures=0 skipped=0
```

`ANDROID_HOME=/opt/android-sdk ./gradlew :app:assembleDebug`: BUILD SUCCESSFUL (the app bundles the mesh classes through `:server`; nothing in `app/` was touched).

## Not run, and why

- The hosted jobs: ubuntu-24.04 JDK 17 (this builder ran JDK 21 only), windows-2025 (no Windows here), and the macOS jobs (none exist in this workflow). **CI not yet run.**
- The multi-process, multi-VM fleet (E5, `mesh-e2e.yml`) and every device row: the 3-node test is in one JVM over loopback.
- `:core:routing:check` (the jacoco 90% branch gate on `Router` and `CooldownRegistry`) was not re-run: `core/routing` is unchanged by this package.
- `LlamaLocalEngine.occupancy()` (not owned); `OfferSpec` advice fields (not owned); the `loadgen` module and its build file (s3-desktop).
- The lab's and UT's known-red tests above were not re-run at the base commit.
- Android instrumented tests; the native engine; the Ubuntu Touch click build.

## Cancellation (caller hang-up)

A request cancelled after an attempt has started (client disconnect, or `MeshBridge` cancelling its job when a write fails) still writes its rows, under `NonCancellable`, before the
cancellation continues (section 1.3, L-L5b): with the mesh on, the cloud attempt's own outcome row (status 499, `meshCode` `client-closed`) when a cloud attempt was live, then the one
terminal row (`terminal = true`, `egress` and `reach` = the furthest class an attempt reached, status 499, `meshCode` `client-closed`). A live peer attempt counts as having reached the peer (the
offer was made); its own rows are the session's. With the mesh off a v1 row (status 499) is written only when content left. `CloudExecutorImpl` hands the pipeline what it had seen (usage, output
size) through `AttemptCtx.partialRow`, so the row carries tokens and cost where known.

> **Update 2026-12-12.** The seven tests named above were updated by the integration of s3-mesh-core (lab W00 vectors, the lab and Ubuntu Touch tests, `S3ContractTest`) and are green; `KNOWN_RED` in `builds_summary.py` is now empty, so any red test in the four builds fails the job.
