# CONTRACT_S3: the S3 contract additions

Package s3-mesh-core. This file carries S3_PLAN section 3 verbatim (copied from `docs/design/program/S3_PLAN.md` at the base commit), followed by the frame and
row table of what was built. Ratification of every item is OD-5 (pending) unless another decision is named. The v1 HTTP contract stays frozen: everything
here is additive and every v1/S2 `RouteRecord` serializes byte-identically (golden tests `S3ContractTest`, under the default `Json` and under
`Json { encodeDefaults = true; explicitNulls = true }`, the configuration of `desktop/node-core JsonlLedgerSink.kt:222`). The Ubuntu Touch sink writes the lab's
`LabRouteRecord`, not `RouteRecord`, so no golden here claims to cover it.

What `core/contract` gained in code: `Egress.PEER("peer")`; the enums `Phase`, `MeshKind` (no LOCATE), `OverheadBasis`, `PeerPath`, `Failover`; 24 nullable
`@EncodeDefault(NEVER)` fields on `RouteRecord`; `AsomHeaders.FAILOVER`; `AsomErrorCode.LEDGER_UNAVAILABLE(503, server_error)`; `SseErrorCodes.MESH_STREAM_INTERRUPTED`
(not an `AsomErrorCode`); `toEchoHeaders` emitting `X-Asom-Egress = (reach ?: egress).wire`, `X-Asom-Served-By: peer:<peerAlias>/<servedModel>` when `servedClass == PEER`,
and `X-Asom-Failover` when set.

A4 (`/v1/models` entries with `owned_by: "asom-peer"`) and A8 (the router reading `max_tokens`, the T16 allow-list on peer attempts) are server and router work and
belong to s3-mesh-router; this package adds no endpoint, request header or AIDL method.

---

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

## Frame and ledger-row table (as built in `:core:mesh`, promoted from `lab/ledger-model`)

Every network event writes a ledger row, fail-closed (design 8.4; FC-1..FC-5; D5(b)). The row kinds are `Phase`/`MeshKind` of the contract. There is no
`LOCATE`. Attempt frames are covered by the attempt's intent and outcome rows; every other frame writes exactly one row on each node that sent or received it
(law L-L16). The row is a `RouteRecord` (the contract record, 24 nullable S3 fields); `MeshLedgerSink.append(RouteRecord)` is synchronous and throws.

| Frame | Type | Ledger class | Row on the sender / receiver | `meshCode` |
|---|---|---|---|---|
| HELLO | 0x01 | CONTROL | `CONTROL` / `CONTROL` | `HELLO` |
| HELLO_ACK | 0x02 | CONTROL | `CONTROL` / `CONTROL` | `HELLO_ACK` |
| GOAWAY | 0x05 | CONTROL | `CONTROL` / `CONTROL` | `GOAWAY:<reason>` (closed set, else `unknown`) |
| ERROR (no attemptId) | 0x06 | CONTROL | `CONTROL` / `CONTROL` | `ERROR:<MeshError>` (closed set, else `UNKNOWN`) |
| ERROR (with attemptId) | 0x06 | ATTEMPT | attempt rows | n/a |
| INFER_OFFER, INFER_ACCEPT, INFER_DECLINE, INFER_BODY, INFER_HEAD, INFER_CHUNK, INFER_END, CANCEL | 0x10 to 0x17 | ATTEMPT | `INFER_SENT` intent+outcome on the requester, `INFER_SERVED` on the lender | outcome code |
| STATE_REQ | 0x20 | CONTROL | `CONTROL` / `CONTROL` | `STATE_REQ` |
| STATE | 0x21 | CONTROL | `CONTROL` / `CONTROL` | `STATE` |
| MANIFEST_REQ | 0x22 | CONTROL | `CONTROL` / `CONTROL` | `MANIFEST_REQ` |
| MANIFEST | 0x23 | MANIFEST | `MANIFEST_SENT` / `MANIFEST_RECEIVED` | `MANIFEST` / the verdict |
| PAIR_HELLO, PAIR_CHALLENGE, PAIR_DECISION, PAIR_COMMIT, PAIR_COMMIT_ACK | 0x30 to 0x34 | PAIRING | `PAIRING` / `PAIRING` | the frame name |
| REVOKE_NOTICE | 0x40 | REVOCATION | `REVOCATION` / `REVOCATION` | `REVOKE_NOTICE` |
| extension | 0x80..0xFF | EXTENSION | received only: `CONTROL` | `EXT_IGNORED` |
| (dial) | n/a | n/a | `DIAL` intent before the connect, outcome after; carries `destAddr`, `addrSource` in qr, hello, user, lastKnown | the dial outcome code |
| (session) | n/a | n/a | `SESSION` row at close, with `overheadBytes` and `overheadBasis` | session code |
| (inbound refused) | n/a | n/a | `INBOUND_REFUSED`, counted and flushed per window | refusal code |

Sources: `core/mesh/src/main/kotlin/xyz/mdhv/asom/mesh/ledger/Frames.kt` and `lab/conformance/ledger/L01-destination-sets.json`, `L02-frame-rows.json`
(read in place; both pass, see MESH_CORE.md Verification).
