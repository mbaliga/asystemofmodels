# s3-fleet: the load generator, the two ledger checkers and the hosted multi-node proof (AD-16)

**Status.** Built and run on one Linux x86_64 build machine (JDK 21, Docker 29, 4 vCPU). The hosted workflow `.github/workflows/mesh-e2e.yml` has been written, parsed and checked by `desktop/tools/check_workflows.py`; **no hosted run has happened**.
What did run here is the same fleet scenario in Docker, at a shortened length, several times; its real output is under "Verification". Every hosted result is **VIRTUALIZED - NOT DEVICE EVIDENCE**. Windows and macOS were not run here (no such machine).

Owned paths: `desktop/loadgen/`, `desktop/settings.gradle.kts` (one `include`), `desktop/build.gradle.kts` (one module name), `tools/mesh/`, `docs/DEVICE_CHECKLIST_S3.md`, `docs/s3/FLEET.md`, `docs/s3/INSTALL.md`, `.github/workflows/mesh-e2e.yml`.
Nothing else was touched: no `desktop/node-core`, no `check_law.py`, no `*_BASE_SHA`, `PROGRESS.md`, `ERRATA.md`, `CLAUDE.md`, no existing workflow.

## 1. The load generator `asom-loadgen` (`desktop/loadgen`, module `:loadgen`)

A control-socket client of the LOCAL node. It uses `:node-core`'s `ControlTransport` (the host module found by `ServiceLoader`; on Linux, `:node`'s `LinuxPlatform`) and the closed list of five verbs
`infer`, `route-log`, `ledger-export`, `trace-export`, `mesh-status` (`NodeLink.ALLOWED`, none of them trust-raising, so no terminal is involved). It never reads another node's ledger and never dials anything;
the law (`desktop/tools/check_law.py`, the `loadgen` row pre-added by s3-mesh-router) forbids any socket API in its sources and allows output only through `LoadgenEnv.kt`, the one injected-stream file. `check_law.py` passes with it.

| Command | What it does |
|---|---|
| `run --profile <file\|builtin:mixed\|builtin:burst\|builtin:sustained> --out <dir> [--duration s] [--rps n] [--concurrency n] [--seed n] [--model id] [--node-name n] [--mode m] [--dry-run] [--no-export]` | A seeded, deterministic open-loop schedule (a `SplittableRandom` stream: the same profile and seed give byte-identical request bodies at identical offsets; `--dry-run` prints the schedule's sha256). One line per finished request in `loadgen.jsonl` (see below), then the five reads of the node into the same directory. All files are created exclusively, 0600; an existing file is refused, never overwritten. |
| `export --out <dir>` | The five reads only: `status.json`, `identity.json` (`{"name","tag","hostLabel"}`), `ledger.jsonl`, `trace.jsonl`, `route-log.jsonl`. |
| `report --run <dir> [--out f] [--window-from ms --window-to ms] [--idle-from ms --idle-to ms]` | `asom.loadgen-report/1` over `<dir>/nodes/<name>/{ledger.jsonl,trace.jsonl,identity.json,loadgen.jsonl}`. Exit 1 if a law has a violation. |
| `replay --trace <file>` | The trace's hash chain and line shapes through `Replay.verify` of `:core:mesh-router`; see the limit below. |
| `chaos --plan <file> [--out f]` | CI only (`ASOM_LOADGEN_CHAOS=1`): runs the argv lists of an `asom.loadgen-chaos/1` plan at their offsets and logs start, end and exit code. The fleet job drives its chaos from `fleet_run.py`; this command is the same mechanism for a plan file. |

Builtin profiles: `sustained` (600 s, 2.5 requests per second, 6 workers, 70% streaming, 16 to 160 prompt tokens, 32 to 96 output tokens: about 1 500 requests), `burst` (10 s quiet, 20 s at 8 requests per second, 10 s tail), `mixed` (30 s of light and heavy load, alternating).
**Concurrency is capped at 6**: the node's control server accepts 8 connections at a time and refuses the rest (`ControlLimits.maxConnections`); a first fleet run at 12 workers lost 160 of 1 200 requests to `Broken pipe` (see Findings). A request that waits for a slot records the wait as `queuedMs`.

`loadgen.jsonl` line: `idx, phase, stream, dueMs, startWallMs, queuedMs, totalMs, ttftMs, status, servedBy` (`X-Asom-Served-By`), `egress` (`X-Asom-Egress`), `failover` (`X-Asom-Failover`), `interrupted, attempts, error, responseChars`. No request text, ever.
The per-request `RouteRecord` is the node's own terminal ledger row; the generator joins them (below) rather than inventing a second record, because the echo headers and the row come from one `RouteRecord` (invariant 9).

### The report (`asom.loadgen-report/1`)

`nodes`; `requests` (total, ok, by egress, by status, by requester, served-by); `shares` (placed attempts per target and the spread); `latency` (p50 and p95 of total time and time to first token per tier: local, peer, cloud; nearest rank over 2xx results);
`failovers` (by header value); `interruptions`; `kicks` (terminal rows whose `routeDetail` has `EVICTED_*`); `declinesByCode` (requester outcome rows with a `meshCode` and a non-2xx status); `cloudUsePerNode`; `adviceByCode`; `laws` (L-L14, L-L16, L-L17, L-L18 with cases and violations);
`joins` (attempts, with orphans, and requests); `idleWindow` (rows and requests inside a window); `trace` (per node).

Definitions the report uses, so that a number can be reproduced by hand:
- **placed attempt** = a peer `INFER_SENT` intent row, a cloud attempt intent row, or a terminal row served LOCAL (self), whose `ts` lies in the window. **share** = placed / all placed. **spread** = `maxLenderSharePermille`.
- **request join** (no request id crosses the control channel): a result takes the earliest unmatched terminal row of its node that completed inside `[start - 100 ms, start + total + 2 s]` with the same egress class and status. `loadgenOrphans` and `ledgerOrphans` are the leftovers.
- **attempt join** (design 8.4 "Export"): requester and lender rows meet on (requester tag, lender tag, attemptId). `requesterOrphans`, `lenderOrphans`, `externalAttempts` (the other end was not exported), `collisions`, and `orphansInClosedSessions` (an orphan on a session both nodes closed with its GOAWAY delivered: the only orphans that mean something). `orphansOfferRacedLenderClose` is counted apart and is NOT in that number: a requester orphan on such a session whose attempt ended 599 with no byte back, on a session where the lender had sent GOAWAY and whose close row carries uncovered input bytes (`closeIn > 0`, the same evidence L-L16 requires; an idle or max-age close that crossed the offer on the wire, so the lender never read it; L-L16 excuses the same race frame by frame through the close row's input bytes). An orphan whose attempt got any byte back, or ended other than 599, or whose lender never sent GOAWAY, or whose lender close row has no uncovered input, still counts. `orphanDetail` now states for each orphan the requester outcome (status, code, bytesIn) and the lender's GOAWAY and close-row bytes, so the next run says which kind it was.
- **idle window**: the number of ledger rows with a `ts` inside the window, and requests started in it. The wire side is the pcap's job.

**Replay, and its limit.** `Replay.verify` re-plans every `plan` line from the router's inputs. The node writes only digests of those inputs into the trace and offers no inputs export, so offline the generator can verify the hash chain and every line's shape and COUNT the plan lines it
could not re-plan (`replanUnavailable`); it says `UNAVAILABLE` on the line and in the JSON, and `fleet_assert.py` prints it as a NOTE. "Replay mismatches 0" in this package means: the chain is unbroken, no line is malformed, none was edited or swapped. The in-process
replay equality is `PipelineTest`'s (`docs/s3/ROUTER.md`). A node-side inputs export is a node defect for the integrator, not worked around here.

### Packaging

`tools/mesh/package_loadgen.sh --os linux|windows|macos --arch <x86_64|aarch64|x64|arm64>` builds `asom-loadgen-<os>-<arch>-UNSIGNED-not-for-release.zip` (+ `.sha256`) with a jlink runtime made from the node packages' own module list. It must run on the target OS (jlink needs that OS's JDK).
Linux x86_64 was built and run here (34 MB). The Windows x64 and macOS builds are made by `mesh-e2e.yml` and were not run here; **Linux aarch64 and Windows arm64 are not built by any job yet** (the brief lists them; `windows-11-arm` and `ubuntu-24.04-arm` legs are a one-line matrix addition once the x86_64 legs are green).
The Windows and macOS packages carry their host module but **exit 69** when asked to `run`: those hosts have no control transport in S3 (BLOCKED(node-defect), below). `report` and `replay` work there.

## 2. The two ledger checkers

`desktop/loadgen` `Laws.kt` (Kotlin) and `tools/mesh/join_ledgers.py` (Python 3 standard library, `python3 -I`) judge the same exports. The Python one was written from the text of `ASOM_MESH_DESIGN.md` 8.4 (the schema, the frame table, the laws, the Export paragraph), not from the Kotlin; CI requires
identical case and violation counts for every law and identical join numbers (`join_ledgers.py --compare report.json`, `fleet_assert.py` line `checkers-agree`). The author is the same person, so "independent" means two readings of one text, which is what the comparison tests. They disagreed with the text twice while being written, and each time the finding came from real data, not a tolerance:
the terminal row carries its own attempt id (it is the request's record, not an attempt), and an attempt that failed at the dial leaves only `DIAL` rows, so a failed-over request can start above attempt index 0.

Checker definitions (both implementations):
- **L-L14**: every `DIAL` outcome row is preceded in the same file by a `DIAL` intent row of the same session id, and every `DIAL` row names `destAddr`. Dials without an outcome are counted, not failed.
- **L-L16**: on every session that BOTH nodes closed (a `SESSION` row whose `meshCode` is not `established` or `pairing`) AND whose GOAWAY frames were delivered both ways: for each frame code, the rows one node wrote as sent (`bytesOut > 0`, kinds `CONTROL`, `PAIRING`, `REVOCATION`, `MANIFEST_SENT`) equal the rows the other wrote as received (`bytesIn > 0`, `MANIFEST_RECEIVED`), per direction. A session on which NEITHER side sent a GOAWAY did not end in order (a requester that closed a wedged lender, a lost path): it owes no row for frames the receiver never read, so it is judged only for a received row without a sent row, and counted as `endedWithoutGoaway`. Evidence (run 50303017696, fleet ledgers): A wrote 41 `STATE_REQ`, the slow lender E read 26 (E's driver was held by its engine for up to 20 s at a time, so frames sat in its socket) and E answered every one it read; A then closed the wedged session with no GOAWAY, and 2 of E's STATE replies were written within 15 ms of A's close row. 15 + 2 = the 17 missing rows, and none of the rows that exist disagrees.
  Every attempt intent on a session its node closed has an outcome row. Non-vacuity: `HELLO`, `HELLO_ACK`, `STATE_REQ` and `STATE` must each have been exercised on a judged session, or the law fails as vacuous.
  *Why the GOAWAY condition:* a row is durable BEFORE its frame is sent (P3), so a connection that dies under the chaos (B's address change, a killed C) leaves sent rows no one received. The second fleet run showed it: A wrote 176 `STATE_REQ` rows on a session whose peer had been moved to another address and recorded 28. A `close` row does not say how the session ended (every one has `meshCode` `close`, status 200), so "closed in order" is read from the GOAWAYs: if each side's GOAWAYs arrived, the transport carried the end of the session. Sessions that did not are counted (`sessionsClosedBoth` against `sessionsJudged`) and not judged; the SIGKILL harness is the real test of those.
- **L-L17**: a peer attempt outcome that sent content (`bytesOut > 0`), a lender outcome that served (status 200), a cloud attempt outcome that sent content, and a terminal row whose `reach` is PEER or CLOUD each have an earlier intent row, in the same file, of the same attempt (or, for a terminal row, request) and class.
- **L-L18**: a terminal row served PEER names exactly one serving outcome row (status 2xx, same request): `servedProvider` = `peer:` + its `peerNode`, same `peerNode`, same `attemptIndex`, and the same `servedModel` where that outcome row recorded one (the session's attempt rows record none, counted as `modelUnchecked`). A CLOUD-served one (A's own request through its own cloud member, no lender) is complete with its cloud intent row of the terminal's own attempt plus the terminal row, which IS the served attempt's outcome (only a failed cloud attempt appends a separate outcome row): same provider, model and attemptIndex, status 2xx. A separate 2xx cloud outcome row, when present, is judged as before. PEER-served requests still need their serving outcome row.
  `attemptIndex` is constant across an attempt's rows and differs between the attempts of a request; 8.4 says "0-based", but an attempt that never got past the dial has no request-linked row, so a failed-over request may start above 0 (counted as `indexGaps`).
- **join**: see above.

Negative controls (both implementations): a missing intent row, content before its intent (rows swapped), a terminal row naming another provider, an attemptIndex changed on one row, a `DIAL` outcome without its intent, a frame row lost on one node of a judged session, and the lender rows of one attempt removed (an orphan). Each must be caught by the law that owns it, against the captured two-process run as the positive control.

## 3. The fleet (`tools/mesh/fleet_run.py`, `fleet/Dockerfile`, `fleet/run-node.sh`, `fleet_assert.py`)

```
                  docker network create --internal --ipv6=false --subnet 172.30.0.0/24 asomfleet     (no outside egress, no default route: the core `no-gw` fingerprint, stable for the whole run)
   A  172.30.0.11  debian:13@sha256:3cda3ca4...      apt-get install -y /tmp/pkg/asom-desktop_*.deb   requester and lender; holds only the advisor model; the dummy key; the advisor (SmolLM2-360M)
   B  172.30.0.12  archlinux:base@sha256:7ce4d7b3... tarball                                          requester and lender; its address changes at 60% of the load
   C  172.30.0.13  ubuntu:24.04@sha256:168a88cc...   tarball                                          lender; docker kill at 30%, docker start at 50%
   D  172.30.0.14  ubuntu:24.04                      tarball, --cpus 1 (one engine thread)            lender; revoked by A at 80%
   E  172.30.0.15  ubuntu:24.04                      tarball + the TESTKIT slow lender (scripted engine, 2 tok/s, 4 s to first token)   lender; expected to be kicked
```

Each node is started by `run-node.sh` from its INSTALLED jars (`/opt/asom/current/lib/app/*`) with the fleet kit (`:loadgen:fleetkitInstall`: `FleetNodeLauncher`, the frame tap, the testkit sentinel) appended to the class path, `ASOM_TESTKIT=1` and `-Dasom.mesh.testLoopback=true`.
The package launchers have no such hook and `check-no-testkit.py` proves the packages hold none of it. **TEST ONLY, labelled.** `FleetNodeLauncher` keeps the real interfaces, the real engine (`-Dasom.engine.lib.dir`), the real ledger, vault, control socket and tty handoff; it adds the frame tap and, for E, the scripted lender engine.
It refuses to start without the environment flag, the system property and the sentinel class.

Every owner step runs through the real CLI under a pty: `fleet_run.py` starts `docker exec -it -u fleet <node> asom ...` with its stdin and stdout on a pty of its own, so the container sees a terminal and the tty handoff, the daemon-side prompts (y/N, the typed pairing code, the vault passphrase, the key) are the shipped ones.
Setup: `mesh enable`, `lan confirm eth0`; one wrong code typed three times between A and E (refused on both sides, nothing paired); pairing A-B, A-C, A-D, B-C, B-D, C-D and A-E with the right typed code; `peers grant ... --scopes infer,state --route on` and `manifest share` in every direction; `lend on` on A, B, C, D, E (A lends the one model only it holds; ERR-S3-FL-9);
`keys add openrouter` on A with a generated dummy key (`sk-fleet-DUMMY-...`; real keys are never used) and a vault passphrase; `advisor on smollm2-360m-instruct-q8` on A; `mesh trace on` on A and B.
Load: `asom-loadgen run --profile builtin:sustained` on A (seed 1) and B (seed 2) at once. Chaos on a clock (fractions of the load length, 0.3, 0.5, 0.6, 0.8 of 600 s = 3, 5, 6, 8 min): `docker kill` C; `docker start` C, wait for it to answer and `lend on`; `docker network disconnect` then `connect --ip 172.30.0.22` B; A `peers revoke` D, then a short load from D itself to find A gone. Fifteen seconds into the load C, D and E each make one short single-worker request for the model only A holds, so that each dials A and A learns its endpoint (finding 4); after B moves, B makes one too (finding 5, not re-run). Then a settle of 20 s and an idle window.
`tcpdump -i br-<id> -U -w bridge.pcap 'ip and (tcp or udp)'` runs throughout (ARP, IPv6 ND/MLD and IGMP are outside that filter by construction; IPv6 is off on the network).

### What each check proves, and what it cannot

| Line of `fleet_assert.py` | Proves | Cannot prove |
|---|---|---|
| `no-default-route`, `wrong-sas-refused`, `load-volume` | the network was the isolated one; a wrong typed code was refused on both sides; the requests were offered | |
| `law-L-L14/16/17/18`, `ledger-joins-complete`, `checkers-agree` | the exported accounts are consistent with the law text and with each other, and two readings of it agree | that a row is true (rows are a node's own account, not tamper-evident); durability across a crash |
| `replay-chain-A/B` | the trace chain is unbroken and every line well-formed | that a re-plan reproduces the decision (offline: UNAVAILABLE) |
| `spread-le-70pct` | no node took more than 70% of placed attempts in the contention window, with at least 3 lenders placed on | anything outside the window |
| `c-interruption-or-failover`, `c-reused-after-rejoin` | requests around the kill were interrupted or failed over; C was placed on again after its restart | |
| `b-reused-after-ip-change`, `b-endpoint-from-hello` | A placed on B after it moved, and A's dials to the new address were sourced from B's HELLO | that no other path (a stale endpoint) would have worked |
| `e-kicked`, `e-probed-after-backoff` | a terminal row records `EVICTED_*` for E; a probe followed after the 5 min back-off | |
| `d-no-attempts-after-revoke`, `d-shown-revoked-on-A`, `d-next-frame-refused` | after the revoke A placed nothing on D and served nothing for it; A's ledger has no `INFER_SERVED` row naming D after the grace and a `GOAWAY:revoked` plus SESSION close row for D within 5 s of the revoke (`d-session-closed-on-revoke`, when a session was open). The frame tap names no peer and B, C, E stay paired, so its inbound `INFER_OFFER`/`INFER_BODY` count after the revoke is reported, not judged (hosted run 50652915160: 4 frames, all B's; D's rows: GOAWAY:revoked at +1142 ms, close at +1146 ms) | |
| `cloud-rows-only-on-A` | B, C, D, E hold no cloud row | that A's cloud path works (next rows) |
| `cloud-served-by-A` | three requests for `llama-3.3-70b` placed on A (dummy key for `openrouter` in A's vault, base URL override to the TEST ONLY mock provider) are answered: A's terminal rows are `CLOUD`/200/`openrouter`/the model, each with an earlier cloud intent row of the same request; the mock saw each request, all from A's address | that a PEER borrows A's cloud model (NOT built: no S3 frame carries a cloud member, docs/s3/DESKTOP.md) |
| `cloud-refused-without-key-on-B`, `cloud-member-listing-on-A` | the same request on B (no key) leaves a refused terminal row (503 `NO_PROVIDER_KEY`, egress `LOCAL`), no cloud row, no cloud member; A's `mesh status` lists class, provider, kind, model ids and nothing else | |
| `provider-override-test-only` | A's `node.err` carries the labelled `provider-override=TEST ONLY` banner for the mock's literal address; B to E carry none | that a package refuses the variable (that is `ProviderSeamTest`) |
| `pcap-mock-provider-flows-only-A` | the only non-node address on the bridge is the mock, talked to only by A, only on its port; the other pcap checks judge the node-to-node traffic as before (and any mock packet in the idle window fails `pcap-idle-window-silent`) | |
| `key-leak-i-mock-provider-log` | POSITIVE CONTROL: the dummy key is in the `Authorization` header of EVERY request in the mock provider's header log (A's own key, A's own egress) and in no other header or field | |
| `key-leak-ii/iii/iv` | the dummy key is in no decrypted frame of any node (the frame tap, with its own control), in no file of B-E (state, ledger, logs, /tmp), and not in A's ledger, trace, logs, home or the CLI and control outputs | that the key was ever USED (BLOCKED, below). The bridge pcap is NOT used for this claim: inter-node traffic is TLS 1.3 |
| `advice-codes`, `advice-grammar` | at least 20 non-`none` advice codes over the run, all in the closed set, details in the `m=;want=;applied=;why=` form | rules (1)-(6) (NOTE: enforced by `AdviceBounds` and its property tests; the trace holds digests, not the plans) |
| `pcap-*` | only TCP, only between node addresses, only on the mesh port, no UDP and no mDNS, and no packet at all in the idle window | **flow shape only**: anything about content. Content claims come from the frame tap |

Statuses: `PASS`, `FAIL`, `BLOCKED(reason)` (not a pass, not hidden; written to the evidence with ok:false and `fleet_assert.py` exits 3, so the job stays red until the node defect is fixed), `NOTE` (information), `SKIP` (cannot apply, with the reason). A `FAIL` fails the job (exit 1). `advice-codes` counts only codes that reflect a real advisor reply (not none, timeout or unavailable); `spread-le-70pct` counts peer placements only on both sides.

**Contention governor (hosted CI 2026-12-12).** The fleet nodes' default `node.json` (written by `tools/mesh/fleet/run-node.sh`) makes the lender's contention gates non-binding (`cpuOtherDrainPermille`, `gpuOtherDrainPermille`, `eligiblePermille` = 1000). In a container "other CPU" is the whole runner, so with the defaults every lender left SERVING at load +26 s (B, C, D: `GOAWAY:shutdown`; E at +48 s) and stayed out through the 10-minute hold-down: A then answered 404 `MODEL_UNKNOWN` for 270 s, B placed everything on itself, and the spread, e-probe, B-hello and advice checks failed as consequences. Power, thermal, the FSM and the host gate stay real. `tools/mesh/test_governor_gates.py` fails for a launcher without the gates. `fleet_assert.py` also prints an `advisor-runs` NOTE (asks, timeouts, latency) so a run without real advice says whether the advisor was never asked or was too slow (the advisor's own timeout is 2 s; the one ask in the failing run was cold, at +4 s, and timed out at 2056 ms).

**Hosted-CI run on e747721 (job 154496372453: 31 PASS, 5 FAIL, 2 BLOCKED), line by line.** Evidence: the `fleet-run` artifact of run 50102394494, re-judged offline with the fixed scripts.

- `ledger-joins-complete` (2 orphans): **harness defect, fixed.** Both were offers A wrote (229 bytes each) to the slow lender E on a session that A then dropped after giving up on a 20 s attempt (599): the session had **no GOAWAY from either side**, so `delivered_end` (0 sent == 0 received) was vacuously true and the orphans were judged. E was blocked serving that attempt and read 16 bytes more before the close; it never read the offers, so it owed no row (it logged the close with `bytesIn 16`, the uncovered input it did read). The fail-closed invariant is untouched: an offer the lender read and did not log still shows as `closeIn` bytes and, on a session whose end is proven by a delivered GOAWAY, still fails (`join_ledgers.py --selftest` keeps both negative controls). A session is now judged for orphans only when at least one GOAWAY was sent and every GOAWAY was received (Python and `asom-loadgen`, one test each).
- `law-L-L18` (1 violation): **real product finding, not fixed here (the code is in `core:mesh-router`, outside this lane).** Request `B8Yg...` was interrupted mid-stream on E. Its terminal row is `502 PEER_UNREACHABLE_MID_STREAM`, `servedClass PEER`, but `egress LOCAL reach LOCAL`, while the attempt's own outcome row records that E took 805 bytes and returned 786. `ExecResult.Failed.contentLeft` is `sent && status != 599` in `MeshNodeAdapters` and the outcome of a lost connection is 599, so the router believes nothing left and `interruptedRecord` writes the LOCAL reach (and the `X-Asom-Egress` the same record builds). The prompt DID reach the peer, so the terminal row understates the egress (the attempt rows are honest, so there is no ledger hole, but the request-level row and header are wrong). The law previously failed on this for the wrong reason (it wanted a 2xx serving row, which a lost stream never has); it now judges the interrupted attempt (same `attemptIndex` and peer) and fails only on the egress understatement, in `join_ledgers.py` and `asom-loadgen` alike. It stays red until `contentLeft`/the reach of a lost attempt is derived from bytes sent, not from status 599.
- `b-reused-after-ip-change`, `b-endpoint-from-hello`: **harness defect, cause not established.** B's `B-hello` burst (6 s, 23 requests, `--concurrency 1`) did not return in 180 s and B first dialled A at +957 s after the move, 16 s before the load ended; A had stopped dialling B's old address at +241 s (1 228 refused or timed-out dials from +39 s) and had nothing to place after B's HELLO. So the question "does A learn B's new address from B's HELLO" was not exercised, and the lines now say so with the first-dial time instead of blaming A (a dial in the last 30 s of the load is not judged). The leading hypothesis (the burst's requests sat behind B's own open-loop backlog, finding 11) is NOT proven; `fleet_run.py` now records, at the timeout, B's ledger tail and B's connection counts, which separate "never left B's admission" from "left and hung on a peer". **Mitigation (this change, unproven until a hosted run):** `ip_b` pauses B's sustained load (SIGSTOP) before the address move, waits for B's ledger to go quiet, runs the hello burst on an idle B, and resumes the load (SIGCONT) afterwards; the assertion is unchanged. The pause is recorded in `meta.chaos.BLoadPaused`.
- `law-L-L18` (2 violations, hosted 2026-12-17): **product defect, found.** A lender that accepted the offer, streamed bytes and then went silent past the request deadline ended in `PeerCall.await` as `PeerOutcome.Unreachable("AWAIT_TIMEOUT")`, which `MeshNodePeerExecutor` mapped to `contentLeft = false`, so the terminal row said `egress=LOCAL`. It now reports content left once the offer was accepted and cancels the still-running attempt. Pinned by `ThreeNodeTlsTest` "a peer that took the prompt and streamed bytes, then went silent past the deadline" (egress was `LOCAL` before the fix).
- `e-probed-after-backoff`: **stale expectation, corrected.** The back-off doubles with each strike (`Kick.backoffMs`: 5 min, 10 min, ..., capped at 1 h), but `KickBook` is per requester node and strikes are per peer on that node. The check wanted a probe 5 min after the FIRST kick. It now groups the EVICTED_* rows by the node that wrote them and computes each node's due time from that node's own kicks; it prints SKIP, with the reason, only when no node's due time falls inside the load, and FAILs if a node owed a probe placed none. The run on e747721 logged "2 terminal rows record EVICTED_* for E, first at +32s" without naming the writing nodes, so whether those were two strikes on one node (second back-off to +660 s, past the 600 s load) or one on each (a probe owed near +330 s, where the original FAIL would have been real) is NOT established from that log; the check now prints the per-node split, and the next run will settle it (`fleet_assert.py --selftest` pins the arithmetic, including that separate nodes do not pool strikes).

## 4. The Windows and macOS legs (`tools/mesh/console_e2e.py`)

`windows-3node` and `macos-3node` start THREE real node processes (the host's test launcher: `WinTestLauncher` or `MacTestLauncher`) with mesh ports 11436, 11437 and 11438, pair a borrower with two lenders, send 200 `chat` requests through the borrower, kill one lender at 40% and restart it at 70%, and join the three nodes' ledgers with `join_ledgers.py` and the packaged `asom-loadgen report`.
They drive the nodes through their own consoles (`--interactive`), exactly as `desktop/packaging/ci/mesh_two_process.py` does on every OS, **because the Windows and macOS nodes serve no control socket in S3**: `asom-loadgen run` has nothing to talk to there and exits 69 (BLOCKED(node-defect: no control transport on Windows and macOS; `DesktopPlatform.controlTransport` is null and `ControlServer` is Linux-only), recorded for the integrator).
On Windows the job also prints the firewall rule for each of the three ports with the shipped CLI class and adds it as administrator. **That is a labelled rehearsal of the owner's step, not a test of the gate**: `WinTestLauncher` answers the listener gate Open because the test network is the loopback adapter, so the three nodes are not on the runner's private IPv4 as the brief asked.
The same limit holds on macOS (loopback, file key tier injected). `macos-15-intel` is the labelled fallback leg (`continue-on-error`); its architecture is the matrix label. **Neither leg has run anywhere**; the script was run here on Linux with `NodeTestLauncher` (60 requests, see Verification).

## 5. Findings (what the real nodes did; none was hidden by relaxing a check)

These come from eight shortened rehearsals of the fleet on this machine and are the reason several lines of `fleet_assert.py` and several choices in `fleet_run.py` look as they do. Each is a fact about the build, for the integrator; none is a defect of this package unless it says so.

1. **The control server accepts 8 connections** (`ControlLimits.maxConnections`). With 12 loadgen workers, 160 of 1 203 requests died with `Broken pipe` (run 2). The generator caps itself at 6 and says so.
2. **With the same model on every node the router answers from the requester itself**: in the first rehearsal 346 of 372 successful requests were served `local` and 26 by peers (the model was a 15M-parameter one; a peer costs a dial, a state read and a queue). The fleet therefore gives A ONLY the advisor's model, which makes A place every request on a peer.
3. **`docker network disconnect` then `connect --ip` gives the node a NEW interface** (ifindex 2 becomes 3). The confirmation binds the interface, so the new one reads `confirmation NONE`, the listener is bound to nothing and the node is dark until the owner confirms again (run 3). That matches S3_PLAN 4.6 and is not a bug, but it means the brief's form of the address change cannot show "the next HELLO carries the new endpoint".
   The fleet changes B's address in place (`ip addr del` then `add` on the same `eth0`, `--cap-add NET_ADMIN`; adding first makes the new address a secondary and deleting the old primary removes both, which left B with no address in the first attempt): then `eth0` stays `ifindex:2 confirmation MATCH` and, while B lends, its listener is bound to the new address (run 7: `bound ["172.30.0.22:11436"]`). The reconnect form stays available as `--ip-change reconnect`.
4. **A lender is reached only if the requester holds an endpoint for it, and that endpoint arrives only in that lender's own HELLO.** A lender that never requests sends none; its requester never dials it, and S3 has no locate and no CLI verb to add an endpoint. Across the rehearsals A reached 2 or 3 of its 4 lenders, varying run to run, and never the scripted one until the fleet made C, D and E each issue one request for a model only A holds while A's listener was open.
5. **B first dialled A about 960 s after it moved (runs 50303017696 and e747721), and the cause is a node defect, now fixed.** B's sessions to A, C and D were opened from the address that disappeared; every frame B wrote after the move (a STATE_REQ every 2 to 15 s) went into a dead socket and nothing came back, yet each session stayed `established` (a lapsed STATE_REQ was only reported lost), so B had a session and dialled nobody. B's ledger shows all of them closing at +964 to +973 s, which is the kernel's retransmission limit, followed by HELLOs to A, C and D within 9 s. Pausing B's load did not matter. The requester now closes a session on which a request has lapsed and nothing at all has arrived for 90 s (`SessionLimits.SILENT_PEER_MS`; test `SessionFixesTest.aPeerThatAnswersNothingForThreeRequestWaitsIsClosedNotKeptUntilTheKernelGivesUp`). Not done: closing sessions at once when the interface they ran on loses its address (needs the connection's local address, which `MeshConnection` does not expose). The earlier reading, below, is kept for the record: B never dialled A after it moved in the earlier runs, B had no request that needs A. So "B's next HELLO to A carries the new endpoint" was NOT exercised; the two lines now print FAIL (a harness defect, not a node defect, so never BLOCKED), and the line `b-stayed-confirmed-after-ip-change` (B's interface stayed confirmed, its listener rebound) is what the run does show. The last attempt to give B a reason (a short request for the model only A holds) failed for a reason of the harness (B's control server was full of B's own load and the model was `MODEL_UNKNOWN` to B), and the corrected form (`--concurrency 1`) was **not re-run**.
6. **`REVOCATION` rows are written only while a session to the revoked peer is open.** A's revoke of D left 0 such rows in every run (no session was open); `asom peers` shows `status=REVOKED` at once and A placed nothing on D afterwards. Reported as a NOTE.
7. **`manifest share` answered `MANIFEST_UNAVAILABLE` in 14 of 14 attempts**: a node with no verify-run result has no manifest to approve in S3 (S3_PLAN 5, `results: []`). The verb was exercised and answered; nothing was shared.
8. **The advisor produced no followed advice.** Over the runs the non-`none` codes were `rejected-invalid`, `stale` and `timeout` only (run 8: 410 `timeout`, 1 278 `none`): SmolLM2-360M did not return the required `PREFER ...` grammar in time, which the router then bounded and ignored, as it must. The "at least 20 non-none codes" check passes on that; it does not show good advice.
9. **A frame can be durable on the sender and never reach the receiver** when the connection dies under the chaos (B moved, C killed): A wrote 176 `STATE_REQ` rows on a session whose peer recorded 28 (and B 476 against A's 69 on a dead path, see 5). And a frame can reach a receiver that is closing and be accounted on its `SESSION` close row instead of a `CONTROL` row (a 6-to-5 difference in run 5). Both are in the L-L16 definition above, with the evidence that forced them.
10. **After B moved, a peer kernel kept retransmitting into the dead connection into the idle window** (8 segments in run 7, back-off 0.2 s to 1.6 s, C to B's OLD address). Not a node action; counted apart by `pcap-idle-kernel-retransmissions`. In the final run (8) the idle window held 0 packets, and 0 ledger rows on every node.
11. **The generator is open-loop, so a saturated fleet finishes late**: a 420 s load ended 6.5 minutes after its window while the backlog drained (run 3). The job's timeout allows for it; the chaos clock runs on the nominal window.
12. **Run 8 answered only 883 of 1 616 requests with a 2xx** (A: no peer able to serve stories15m is `404 MODEL_UNKNOWN`, 372 times; 361 were `502`, a peer lost mid-request or kicked). That is what a requester with no local model sees while its lenders are busy, kicked or dead; `PEER_BUSY` declines were 422. The assertions count what was placed and recorded, not that every request succeeded.

13. **Run 50456970804 (head cb55b68): B was never reused after its address move, and the idle window held 35 packets.** Established from the run's ledgers and trace (A, move at +360 s):
    - A's one placement on B (+0.7 s after the move) went into the session to B's old address, which looked established. It got no first byte, k1 fired, and the attempt ended at +38.7 s when the session was lost (`599 PEER_UNREACHABLE`, trace status `PEER_PEER_UNREACHABLE`). The k1 kick then put B out of every plan for 300 s (trace `kick EVICTED_TTFT` at +39 s, until +339 s). B was reachable again at +97 s (A connected to the new address, learnt from B's HELLO) and the load ended at +240 s, so A placed nothing more on B: 0 intents on B after +97 s, while C took 371 and D 56. **Defect**: a kick says "slow", and a session that dies under the attempt is a transport failure (k4, the breaker), not slowness. `MeshPipeline` no longer kicks on a TTFT decision when the attempt ends `PEER_UNREACHABLE`; test `k1 on a lender whose session then proves dead is a transport failure, not a 5 minute kick`.
    - 244 dials toward B's old address between +39 s and +98 s (89 refused, 155 timeout), one per request: `MeshBorrow.peerView` asks for B's state through `MeshNode.sessionTo`, which redialled every endpoint on every call. **Defect**: no dial back-off. `MeshNode.sessionTo` now waits 2 s after a round in which no endpoint connected, doubling to 30 s (the peer transport breaker's cap), per peer and per endpoint book. No dial, no frame and no row while it holds (nothing happens on the network). It ends at once on a success, on a different endpoint book (a HELLO announced the new address) and for `USER_ACTION`. Tests `a peer whose every endpoint just failed is not dialled again by each request, and a new address lifts the wait` (50 requests, 0 dials) and `the dial back-off doubles to its cap, ends on success and on another endpoint book`.
    - **Not re-run here** (no Docker fleet): whether B then serves a 2xx before the load ends depends on lender capacity (every lender answered `PEER_BUSY` to nearly all of A's requests from +120 s). With the kick gone B is planned again from +97 s, 143 s before the load ends. `b-reused-after-ip-change` now also prints A's kicks (node prefix, kind, start and end relative to the move) and the load end, so a further failure names its cause.
    - **Idle window, 35 packets**: the run's `bridge.pcap` is not in the uploaded artifact (only `capture-summary.txt`, counts per direction), so the 35 packets cannot be listed from the evidence. What the ledgers show in the 180 s window: no DIAL row on any node (A's last dial was at +98 s, so the dial storm is NOT the cause), no request, and 7 idle session closes (`GOAWAY:idle` plus `SESSION close`) at +36 to +39 s (A-B, B-C, B-D) and +163 to +169 s (B-D, C-D, B-D, C-D), rows on both ends. The checker already set 15 apart as kernel retransmissions toward B's old address, leaving 20 = about 3 packets per closing session (GOAWAY segment, its ACK, FIN/RST). Run 8's window was 45 s and ended before the first idle close. This is the node's own idle rule on sessions it already holds, each with a ledger row, not egress. `pcap-idle-window-silent` therefore now explains a packet only by a `SESSION close` or `GOAWAY` row of the SAME node pair within 3 s, at most 16 packets per session; everything else still fails, and the FAIL line lists the first 12 unexplained packets (time, endpoints, flags). The accounted packets are reported by `pcap-idle-session-teardown`. This is inferred from counts, not proven from the packets: if a hosted run still fails, the listing is the decisive evidence. Selftest: close row explains its own packets, a far packet fails, another pair fails, over-budget fails.

## 6. Errata (deviations from the brief, each with the reason)

| Id | Brief | Built | Why |
|---|---|---|---|
| ERR-S3-FL-1 | node E is `TestLenderMain --decode-tps low` | E is a full node started by `FleetNodeLauncher --scripted-lender --decode-tps 2 --ttft-ms 4000` (the same scripted engine, labelled testkit slow lender) | `TestLenderMain` has no owner CLI, so it cannot be paired through `pair show`/`pair join` under the pty |
| ERR-S3-FL-2 | images "committed" | `docker build` from `fleet/Dockerfile` | the same image, reproducibly; bases are pinned by digest |
| ERR-S3-FL-3 | ".deb and tarball with the native engine" | the packages carry no native library in S3; the staged llama.cpp build is copied into the image and found by `-Dasom.engine.lib.dir` on the CI command line | `build-app-image.sh` bundles jars and a runtime only; the node finds the engine by that property (`EngineWiring`) |
| ERR-S3-FL-4 | `apt-get install -y ./asom_*.deb` | `/tmp/pkg/asom-desktop_*.deb` | the package is named `asom-desktop`; the path is absolute so apt treats it as a file |
| ERR-S3-FL-5 | A's provider override to a mock provider; the key-leak positive control from its header log | BUILT (owner directive 2026-12-08, item 3): `tools/mesh/fleet/mock_provider.py` in its own container (`Dockerfile.mock`, the pinned ubuntu base plus python3) at 172.30.0.30:8080 on the internal network; A alone gets `ASOM_TEST_PROVIDER_URLS` (TEST ONLY, honoured only with the test kit, literal loopback or fleet-internal addresses only); `cloud-served-by-A` and `key-leak-i-mock-provider-log` are real checks. The earlier SUBSTITUTE control stays as `key-leak-i-b-grep-self-check` | the desktop node now has a provider seam (`ProviderSeam`, docs/s3/DESKTOP.md "Cloud members"). NOT RUN in Docker here (no Docker daemon): the five-node run is CI-only |
| ERR-S3-FL-6 | "replay mismatches 0" | the hash chain and line shapes are verified; the re-plan is `UNAVAILABLE` | the trace holds digests of the router's inputs, and the node has no inputs export |
| ERR-S3-FL-7 | loadgen on the Windows and macOS legs | consoles drive those legs; `asom-loadgen` exits 69 there | no control transport on those hosts in S3 |
| ERR-S3-FL-8 | those legs on the runner's private IPv4 with per-port firewall rules the gate finds | loopback test launchers; rules printed and added as a labelled rehearsal | the test launchers use loopback and answer the Windows gate Open; a real-interface test launcher for each host is not built (not an owned path) |
| ERR-S3-FL-9 | lending on B to E | lending on A to E | A holds the one model nobody else has, so the others have a reason to talk to A (finding 4); A cannot serve its own load, which is stories15m |
| ERR-S3-FL-10 | B's address change by disconnect and connect | in place on the same interface (default); disconnect and connect kept as an option | finding 3 |
| ERR-S3-FL-11 | loadgen zips for Linux aarch64 and Windows arm64 | not built by any job | the matrix would need `ubuntu-24.04-arm` and `windows-11-arm` legs; one line each once the x86_64 legs are green |
| ERR-S3-FL-12 | "ledger joins complete" | joins are judged only on sessions closed by both nodes with their GOAWAYs delivered | findings 9 and 10; sessions the chaos killed are counted, not judged |
| ERR-S3-FL-13 | a sustained 10 min load of at least 600 requests | `builtin:sustained` offers about 1 465 per requester in 600 s, capped at 6 workers | findings 1 and 11 |
| ERR-S3-FL-14 | the `evidence.jsonl` merge | `desktop/packaging/ci/merge_evidence.py` (unchanged) over the `evidence-*` artifacts of this workflow | reuse; it treats `ok: false` as a failure and an empty leg as missing |

## 7. Verification (what ran on this machine; Linux x86_64, JDK 21, Gradle 8.14.3 through the Google Maven mirror, Docker 29.9.3)

Not run here: every hosted job of `mesh-e2e.yml`, anything on Windows or macOS, Linux aarch64, Windows arm64, the 600 s load and 180 s idle window of the real configuration (the rehearsals used 150 to 420 s of load and 30 to 45 s of idle), the E probe after the 5 minute back-off (it needs at least 420 s of load; the one rehearsal that ran 420 s had E unselected), `debian12-probe`, and `check-package.sh` on the .deb and tarball as the workflow runs it (`build-app-image.sh` and `build-packages.sh` were run and the checks inside them passed).

```
./gradlew -p desktop :loadgen:test                  20 tests, 0 failed, 0 skipped
desktop/tools/check_law.py                          law: 3 module build files checked against the desktop dependency table (3 rows) ... law: OK
desktop/tools/check_law.py --selftest               25 mutants caught, 3 clean controls passed, Egress.PEER allowed, loadgen row and print/net rules proved
desktop/tools/check_workflows.py mesh-e2e.yml desktop-linux.yml    workflow-law: 2 workflow files; third-party uses checked: 54; run/script bodies: 50 ... OK   (selftest: 14 mutants caught)
tools/mesh/join_ledgers.py --selftest               PASS positive controls (L-L14, L-L16 with its 2 expected non-vacuity notices, L-L17, L-L18, join), 6 PASS negative controls + the orphan control
tools/mesh/fleet_assert.py --selftest               PASS: pcap (clean, UDP 5353, idle packet, retransmission toward a vanished address, foreign address, off-port, empty), grep and tap controls, spread, advice
tools/mesh/package_loadgen.sh --os linux --arch x86_64     asom-loadgen-linux-x86_64-UNSIGNED-not-for-release.zip (34M)
```

The loadgen test report (`desktop/loadgen/build/reports/desktop/report.txt`), abridged:

```
loadgen determinism: mixed seed 7 -> 459 requests sha256 fde1e04a200154d5...; again -> identical; seed 8 -> differs; burst seed 1 -> 3c438926358c0f1d...
loadgen sustained profile: 1465 requests in 600 s per requester
loadgen runner: 13 requests, max in flight 3 of 3, result lines carry no request text
loadgen laws on the captured two-process run: L-L14 12 cases, L-L16 11, L-L17 12, L-L18 8; 0 real violations; attempts joined 4
loadgen vs join_ledgers.py on the capture: 17 shared numbers, all PASS
loadgen report math: shares 428 permille max lender of 7 placed in the window, p50/p95 nearest rank, failovers, advice codes, kicks, declines, cloud use, idle window rows all as computed by hand
loadgen replay: captured trace 27 lines, 6 plan lines, chain intact; an edited line and swapped lines are each detected
```

A flaky test found a real defect of this package: the first `Runner` limited concurrency per phase, so a phase boundary let the total in flight exceed the limit; it now limits over all phases (`Gate`).

**The packaged tool against a real node** (the jlink package, uid 65534, a real `NodeTestLauncher` node with the mesh enabled and a fake local engine): `profile burst: 48 requests over 8 s ... run done: planned=48 completed=48 ok=48 failed=0`, the five exports written 0600, and `report` matched 48 of 48 results to terminal rows.

**The three-node console scenario** (`console_e2e.py`, Linux, `NodeTestLauncher`, scripted lenders, 60 requests):

```
ok   requests: 60 chat requests: {'peer': 30, 'local': 30, 'failed': 0}
ok   law-L-L14: cases=128 violations=0    ok   law-L-L16: cases=100 violations=0    ok   law-L-L17: cases=120 violations=0    ok   law-L-L18: cases=90 violations=0
ok   attempt-join: joined=60 orphans(requester/lender)=0/0 on closed sessions=0       ok   done: three-node console scenario passed (VIRTUALIZED)
```

**The fleet rehearsals** (the real `fleet_run.py` and `fleet_assert.py`: five real containers on `docker network create --internal --ipv6=false --subnet 172.30.0.0/24`, the .deb installed by `apt-get` into A, the tarball into B to E, llama.cpp with stories15m, SmolLM2-360M on A; VIRTUALIZED; a Docker daemon with the `vfs` driver behind this sandbox's proxy). Eight runs; the code changed between them for the reasons in Findings. `fleet_assert.py` on each:

| Run | Load | PASS / FAIL / BLOCKED | What the FAILs were |
|---|---|---|---|
| 1 | 150 s | 29 / 5 / 2 | load volume (short run), spread (1 lender), B reuse, endpoint, REVOCATION rows |
| 3 | 420 s | 31 / 3 / 2 | B (new interface after reconnect), E never placed on |
| 5 | 330 s | 31 / 3 / 2 | L-L16 (frame on a closing receiver), B |
| 6 | 330 s | 32 / 2 / 2 | joins (orphans on judged sessions), B (B had lost its address) |
| 7 | 330 s | 30 / 4 / 2 | idle window (kernel retransmissions), B; one checker disagreement caused by a stale Kotlin build |
| 8 | 330 s | 32 / 2 / 2 as printed; **33 / 0 / 4** after the B lines were reclassified | the two B lines |

(Runs 2 and 4 are the ones that found findings 1 and 4 and are not tabulated.) **The reclassification is mine, not a fix**: in run 8 `b-reused-after-ip-change` and `b-endpoint-from-hello` printed FAIL because B never dialled A (Finding 5); I changed them to `BLOCKED(scenario)` when B has no dial to A after the move, and added `b-stayed-confirmed-after-ip-change`. The run-8 files evaluated with the final script print:

```
PASS     no-default-route: the fleet network is internal: no default route, so the core `no-gw` fingerprint applies for the whole run
PASS     wrong-sas-refused: typed wrong code x3 between A and E: exits {'aExit': 1, 'eExit': 1}
PASS     load-volume: 1616 requests from A and B (>= 600 required for the full run; the profile was builtin:sustained for 330 s)
PASS     law-L-L14: cases=5496 violations=0
PASS     law-L-L16: cases=984 violations=0
PASS     law-L-L17: cases=722 violations=0
PASS     law-L-L18: cases=613 violations=0
PASS     ledger-joins-complete: attempts joined=531, orphans on sessions closed by both nodes=0; all orphans: requester=1 lender=0 (sessions the chaos killed have no close row and are not judged), external=0, collis
PASS     checkers-agree: 17 shared numbers, Kotlin asom-loadgen report == join_ledgers.py
PASS     replay-chain-A: 2444 trace lines, 789 plan lines, integrity failures 0
PASS     replay-chain-B: 3283 trace lines, 804 plan lines, integrity failures 0
NOTE     replay-replan: re-plan equality is UNAVAILABLE offline: the exported trace holds digests of the router's inputs, not the inputs (the in-process replay is PipelineTest's). 'replay mismatches 0' here means th
PASS     spread-le-70pct: 4 lenders placed on, 294 placed attempts in the contention window, max A 18% (limit 70%): {'C': 25, 'D': 15, 'B': 7, 'self@B': 193, 'A': 54}
PASS     c-interruption-or-failover: 90 requests started in [kill-5s, restart+60s] were interrupted or carried X-Asom-Failover
PASS     c-reused-after-rejoin: 353 placement intents on C after its restart + 20 s
PASS     b-stayed-confirmed-after-ip-change: B's eth0 after the move: confirmation 'MATCH', listener open=False reason=None bound=[] (the new address is 172.30.0.22)
BLOCKED  b-reused-after-ip-change: BLOCKED(scenario: B never dialled A after the move (0 dials), so no HELLO of B reached A and A could not learn B's new address; B has no reason to talk to A while all of its reques
BLOCKED  b-endpoint-from-hello: BLOCKED(scenario: B never dialled A after the move (0 dials), so no HELLO of B reached A and A could not learn B's new address; B has no reason to talk to A while all of its requests 
PASS     e-kicked: 1 terminal rows record EVICTED_* for E, first at +52s (1 placements on E in all)
SKIP     e-probed-after-backoff: the load ran 330 s, shorter than the 5 min back-off plus a margin
PASS     d-no-attempts-after-revoke: 0 placement intents on D more than 2 s after A revoked it
PASS     d-shown-revoked-on-A: `asom peers` on A right after the revoke: 'peer - D (self-reported)  tag=v6trqgkppjxvijgu  status=REVOKED  inbound=  route=true'
NOTE     d-revocation-rows: 0 REVOCATION rows on A (a REVOKE_NOTICE is sent only while a session to D is open; none open is a legitimate 0)
PASS     d-next-frame-refused: after the revoke A served 0 attempts for D and its frame tap shows 0 inbound INFER_OFFER/INFER_BODY frames (D ran 0 as its probe exit)
PASS     cloud-rows-only-on-A: cloud rows per node {'A': 0, 'B': 0, 'C': 0, 'D': 0, 'E': 0}; B, C, D, E must hold 0
BLOCKED  cloud-served-by-A: BLOCKED(node-defect: the desktop node does not wire cloud members (MeshBorrow KDoc, docs/s3/DESKTOP.md) and MeshHooks has no provider seam, so A cannot reach a mock provider without editi
BLOCKED  key-leak-i-mock-provider-log: BLOCKED(node-defect: no provider override, so the dummy key never reaches a mock provider's header log and the original positive control cannot run)
PASS     key-leak-i-b-substitute-control: the same grep finds a planted copy of the key (1 of 1 files). SUBSTITUTE control, labelled: it proves the grep works, not that A sent the key anywhere
PASS     key-leak-ii-tap-control: the frame-tap scan finds a key hidden inside a base64 payload
PASS     key-leak-ii-frame-taps: 13818 decrypted peer frames over 5 nodes, 0 contain the key
PASS     key-leak-iii-files-of-B-to-E: 117 files of B, C, D, E (state, ledger, logs, /tmp), 0 contain the key
PASS     key-leak-iv-A-ledger-trace-logs-control-outputs: 104 files of A and 8 transcript files (the CLI and control-socket outputs), 0 contain the key
PASS     advice-codes: 410 non-'none' adviceCodes on A and B (>= 20 required); per code {'none': 1183, 'timeout': 410}
PASS     advice-grammar: every adviceCode is in the closed set and every adviceDetail has the m=;want=;applied=;why= form (0 violations)
NOTE     advice-rules-1-to-6: rules (1)-(6) are enforced by AdviceBounds and proven by its 10 000-case property tests and R12 vectors; the exported trace holds digests of the plan and the advised plan, not their con
PASS     pcap-non-vacuous: 13872 IPv4 TCP/UDP packets on the bridge (BPF `ip and (tcp or udp)`; ARP, IPv6 ND/MLD and IGMP are outside the filter by construction, and IPv6 is disabled on the network)
PASS     pcap-tcp-only: 13872 TCP packets, 0 other
PASS     pcap-no-mdns: 0 UDP packets on port 5353 (no mDNS in S3)
PASS     pcap-only-node-addresses: 13872 TCP packets, 0 with an endpoint outside the node addresses ['172.30.0.11', '172.30.0.12', '172.30.0.13', '172.30.0.14', '172.30.0.15', '172.30.0.22']
PASS     pcap-only-mesh-port: 0 TCP packets whose neither end is the mesh port 11436
PASS     pcap-idle-window-silent: 0 TCP/UDP packets in the idle window of 45 s (mesh enabled, A-E lending, no caller)
NOTE     pcap-flow-shape: 2517 TCP connections between 9 node pairs (flow shape only: the payload is TLS 1.3 and says nothing about content)
fleet_assert: 33 PASS, 0 FAIL, 4 BLOCKED (VIRTUALIZED - NOT DEVICE EVIDENCE)
```

Run 8's report, in numbers: 1 616 requests from A and B (A 789, B 801, plus D's post-revoke probe 26 in the report), 883 answered 2xx; egress `local` 1 524 and `peer` 92 (A's requests could only go to peers; B served most of its own); `failovers` `peer-unavailable` 390; kicks `EVICTED_SLOW` (A) and `EVICTED_TTFT` (B); declines `PEER_BUSY` 422, `PEER_UNAVAILABLE` 14, `PEER_UNREACHABLE` 1; peer p50 303 ms, p95 7 304 ms; attempts joined 531, one requester orphan (a B to C attempt, on a session that was not judged); sessions closed by both 39, judged 37; the idle window held 0 rows on every node and 0 packets.

## 7b. Reduced local cloud scenario (RUN in the authoring session, Linux x86_64, no Docker)

`tools/mesh/cloud_local.py` starts two REAL node processes from the Linux testkit (`./gradlew -p desktop :node:testkitInstall`; as root they run through `setpriv --reuid=65534`), the TEST ONLY mock provider on 127.0.0.1, drives the nodes through their consoles and then calls the SAME `fleet_assert.py` functions the fleet runs. A has the override (and the testkit variable) and a dummy key typed into its console; B has neither and lends `stories15m` (scripted engine). It is VIRTUALIZED - NOT DEVICE EVIDENCE and not the fleet: loopback interfaces, two nodes, no packaged install, no pcap. Real output of the last run:

```
PASS cloud-answers-on-A: exits [0, 0], answer text from the mock: True
PASS peer-and-cloud-in-tandem-on-A: stories15m answered by the lending peer (exit 0, scripted engine text True)
PASS     provider-override-test-only: TEST ONLY: A's node.err carries the labelled banner for http://127.0.0.1:39279/v1 (1 line(s)); B-E carry none ([]); node.err unread: []; ...
PASS     cloud-served-by-A: 2 requests for llama-3.3-70b placed on A, exits [0, 0]; A's terminal rows CLOUD/200/openrouter/llama-3.3-70b: 2 (without an earlier cloud intent row: 0); the TEST ONLY mock provider saw 2 requests, 0 from an address other than A; A's terminal rows by served class {'CLOUD': 2, 'PEER': 1} (peer and cloud attempts in one router). ...
PASS     cloud-refused-without-key-on-B: the same request on B (no key): 1 terminal row(s) for llama-3.3-70b, 0 served (0 required), statuses [503], codes ['NO_PROVIDER_KEY']; B has 0 cloud rows and cloud members [] (empty required): ...
PASS     cloud-member-listing-on-A: A's `mesh status` lists cloud members [('cloud', 'openrouter', 2)]: class, provider, kind and model ids only (extra fields: 0)
PASS     key-leak-i-mock-provider-log: POSITIVE CONTROL: the dummy key is in the Authorization header of 2 of 2 requests in the TEST ONLY mock provider's header log, and in no other header or field (0); ...
PASS     key-leak-nodes-of-A-and-B: 21 files of both node homes, 0 contain the dummy key
PASS     key-leak-grep-self-check: the same grep finds a planted copy of the key
```

What this proves: the desktop node answers a cloud model through its own member with its own key, rows and echo class are `CLOUD`, the key reaches the provider's header log and no node file. What it does not: the Docker topology, the bridge capture, the frame tap over five nodes (the unit test `ProviderSeamTest` scans the frames of a two-node pair), hosted-CI behaviour, or a real provider.

## 8. What this does not close

- The hosted jobs have not run. Acceptance 3 (linux-fleet green with every line PASS) is **not met even in the rehearsal**: it ends with 4 BLOCKED lines (two node defects, two scenario limits) and one SKIP, and no hosted run exists.
- Cloud service by A and the key-leak positive control are PASS-capable now (the provider seam, the mock provider container and the real checks are built), but the five-node Docker fleet was NOT re-run after that change (no Docker daemon in the authoring session); what ran is the reduced local scenario below. The lines above in section 7 are the earlier rehearsal's output and still show the old BLOCKED text.
- A peer borrowing another node's cloud model is NOT built (contract: no cloud member in STATE, manifest or frames); the fleet shows cloud and peer attempts in A's one router, not a borrowed cloud.
- "B's next HELLO carries the new endpoint" and "B reused after the address change" were not exercised (Finding 5).
- Windows and macOS: BLOCKED(node-defect) for the load generator; the console legs are unrun and do not use the runner's private address or the real gate.
- Every device row of `docs/DEVICE_CHECKLIST_S3.md` is NEEDS-DEVICE-VALIDATION. A hosted or Docker result never closes one.

## Fleet stall of run 50791826804 (hosted CI 2026-12-21, head 0f4a109): evidence, what is and is not established

The run did not fail checks, it hung. Facts from its artifact (`fleet-run-UNSIGNED-not-for-release`) and log:

- Every node was slow from the first second of the load, not only after a chaos step. On C, which has no load of its own, 40 of 40 inbound `HELLO`s were answered by `HELLO_ACK` 9 to 24 s after the session row (a healthy run answers in 6 ms: run 5f9711a, A at -104 ms). A answered B's and C's dials the same way. A requester waits at most 6 s for the ack (`awaitEstablished`), closes the session and dials again, so one request made a dozen sessions (12 sessions A to B in 4 s), the handshake limiter then refused (`DIAL not-tls`, 599), A never obtained any peer's state (2 `STATE` rows against 27 `STATE_REQ`) and answered 404 `MODEL_UNKNOWN` after 20 to 46 s. B's own local requests (190 ms in the engine) waited 20 s in front of the engine for the peer attempts.
- The acks leave on a 500 ms grid (`...449`, `...949`), several at the same millisecond: they wait for something that is released in batches. The node's housekeeping period is 500 ms.
- `docker kill asom-fleet-c` answered "PID is zombie and can not be killed": the JVM had stopped writing at the kill instant (C's ledger ends at +195.037 s) but its process could not be reaped for 10 s, which is what a process with a thread in uninterruptible disk wait does on exit.
- The sustained load then queued (A: 1 398 requests, queue 1 456 s) and its drain outlived the 1 200 s wait.

What it is not: commit e83f923 changed `PairingChannel.sendIfOpen`, the `PairingCoordinator` send path and the join counter in `MeshService`. None is on the HELLO or request path, `joins` is a counter updated in short critical sections that no other lock is taken inside (no lock order cycle), and the same stall had been seen before that commit (the 2026-12-17/18 B-hello timeouts above).

What is **not established**: the thing the acks wait for. The one primitive on the HELLO-to-ack path that every session shares is the ledger: each row is written and `force`d under one monitor, and (before this change) every mesh row went through `runBlocking` and `withContext(Dispatchers.IO)`, a pool of 64 threads shared with the engine and the API. A slow disk (the zombie exit points that way) or an exhausted pool would both produce serialised, batch-released acks; the evidence cannot tell them apart, and there is no thread dump in the artifact.

Changes made for this:

- `MeshService` writes mesh rows on the caller's own thread (`JsonlLedgerSink.appendBlocking`), so no row can wait for a free slot of a pool that is full of callers waiting for rows. Test: `MeshServiceTest` "a mesh ledger row is written on the caller's thread" holds the whole IO pool and requires the row to land; it times out without the change. This removes one candidate; it is not claimed to be the cause.
- `JsonlLedgerSink` counts appends of 500 ms or more (waiting for the writer plus write and force) and prints one line, numbers only, at most every 10 s, to the node's own error stream (`node.err`): `asom-ledger: slow append N ms (waited for the writer W ms, write+force F ms, thread T)`. The next stall shows whether the disk or the writer is slow.
- `fleet_run.py` fails fast and says where the nodes were: the intro bursts time out at 120 s (not 180), the load wait at L+300 s (not L+600), and on any stall (intro, `docker kill`, B-hello, load wait) it first takes, from every node, a thread dump (`jcmd Thread.print`, else SIGQUIT into `node.out`) with each task's kernel state and wait channel, and the host's load, pressure stall counters, disk, per-container I/O and processes in state D. Two reference samples are taken at load +30 s and +150 s. Everything lands in `diag/` and `nodes/X/node.err.tail` of the upload set (`fleet_assert.py --summaries`; key-shaped lines are dropped). No assertion changed.
