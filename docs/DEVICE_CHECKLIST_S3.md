# Device checklist - Step S3 (the mesh, on the owner's fleet)

Every row starts as `NEEDS-DEVICE-VALIDATION` (NDV). A human on a real device fills the fields and changes `status` to `VERIFIED` (or `FAILED`). A platform counts as device-verified only
with at least one row whose status is not NDV and whose `device model`, `OS build` and `app build sha` are filled (the same reading as `docs/DEVICE_CHECKLIST_S2.md` and
`tools/evidence/matrix.py`). Never paste fabricated output: `evidence` is pasted command output or a screenshot path. **Hosted CI runs are VIRTUALIZED - NOT DEVICE EVIDENCE and never
close a row here** (AD-10): `mesh-e2e.yml` (five real nodes in Docker, three-node Windows and macOS jobs) proves that the software behaves; only your devices prove that your devices do.

The fleet this list is written for (AD-11): one **Mac, Apple silicon**; one **Windows Surface Laptop** (read its architecture first: Settings > System > About > "System type", `ARM64` or `x64`;
both builds ship); **N Android phones**; one **headless Debian** host (the `.deb`, CLI only, no UI); **two Arch Linux KDE desktops** (node plus the Linux UI). Builds are the UNSIGNED CI artifacts of
the workflow runs (AD-12); `docs/s3/INSTALL.md` says where to get each and how to get past each OS's first-run warning. Names used below: `MAC`, `SURFACE`, `PHONE-1..N`, `DEBIAN`, `ARCH-1`, `ARCH-2`.

Tools: `asom` (the owner CLI), `asom-loadgen` (`asom-loadgen-<os>-<arch>-UNSIGNED-not-for-release.zip` from `mesh-e2e.yml`), `join_ledgers.py` (`tools/mesh/`, any machine with Python 3).
**What the load generator can reach:** the Linux control socket only. On Windows and macOS the node serves no control socket in S3 (the verbs run in `asom-node --interactive` or the Compose app), so
`asom-loadgen run` exits 69 there and says why; drive load from DEBIAN and an ARCH box, and from the phones' "Mesh test burst". Read ledgers from every device with its own export (row S3.20).

## S3 index (what every section below repeats)

| Id | Check | Devices |
|---|---|---|
| S3.01 | Install the UNSIGNED artifact | all |
| S3.02 | Mesh enable and LAN confirm | all desktops, phones |
| S3.03 | The listener gate of the OS | SURFACE, MAC, DEBIAN, ARCH-1, ARCH-2 |
| S3.04 | Pair every pair of devices | all |
| S3.05 | A wrong code is refused | any two |
| S3.06 | Grants and manifest view-first | all paired |
| S3.07 | A key on ONE desktop and ONE phone only | MAC or ARCH-1; PHONE-1 |
| S3.08 | Advisor on one node, on and off | ARCH-1 (or MAC) |
| S3.09 | Lending on | every device that should lend |
| S3.10 | 30 minutes of sustained load from two requesters and a phone burst | DEBIAN, ARCH-1 (or -2), PHONE-1 |
| S3.11 | Kill -9 a lender | DEBIAN or ARCH-2 as the lender |
| S3.12 | Close a laptop lid | SURFACE, MAC |
| S3.13 | Unplug a phone lender | PHONE-1 or PHONE-2 |
| S3.14 | DHCP renewal or an address change | any two |
| S3.15 | Android: reconnect Wi-Fi | PHONE-1..N |
| S3.16 | Revoke | any two |
| S3.17 | tcpdump on an Arch box | ARCH-1 (root) |
| S3.18 | 30 minutes of quiescence | every device |
| S3.19 | Heat and battery (notes, no claims) | PHONE-1..N, SURFACE, MAC |
| S3.20 | Export ledgers and run the checkers | every device that took part |
| S3.21 | Owner facts (OD-S3-11) | DEBIAN, SURFACE |

## Which rows each device class runs

| Class | Rows |
|---|---|
| MAC: Mac, Apple silicon (macOS) | S3.01 S3.02 S3.03 S3.04 S3.05 S3.06 S3.07 S3.08 S3.09 S3.12 S3.14 S3.16 S3.19 S3.20 |
| SURFACE: Windows Surface Laptop (x64 or arm64) | S3.01 S3.02 S3.03 S3.04 S3.06 S3.09 S3.12 S3.16 S3.19 S3.20 S3.21 |
| PHONE: Android phones (repeat per phone) | S3.01 S3.02 S3.04 S3.05 S3.06 S3.07 S3.09 S3.10 S3.13 S3.15 S3.19 S3.20 |
| DEBIAN: Headless Debian (the .deb, CLI only) | S3.01 S3.02 S3.03 S3.04 S3.09 S3.10 S3.11 S3.14 S3.16 S3.18 S3.20 S3.21 |
| ARCH: Two Arch Linux KDE desktops (node plus Linux UI) | S3.01 S3.02 S3.03 S3.04 S3.06 S3.08 S3.09 S3.10 S3.11 S3.14 S3.16 S3.17 S3.18 S3.19 S3.20 |

AD-16 actions and where they are: pair all (S3.04), sustained load (S3.10), kill and rejoin (S3.11, S3.13, S3.14), read per-node ledgers and router decisions (S3.20, S3.08).

## MAC: Mac, Apple silicon (macOS)

### DV-S3-MAC.01 Install the UNSIGNED artifact

**Steps.** Download the artifact for the device (docs/s3/INSTALL.md), clear the first-run warning that OS shows for unsigned software, start the app or node. Record the build sha (`asom-node --version`, Settings > About, or the APK's About screen).

**Expected.** The app or node starts. `asom-node --version` prints `UNSIGNED, not for release`. Nothing listens yet: `ss -ltn` (Linux), `netstat -an` (Windows, macOS) show no mesh port.

**Evidence to paste.** version output, the warning you cleared (screenshot path)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.02 Mesh enable and LAN confirm

**Steps.** `asom mesh enable` (answer y), then `asom lan confirm` to list networks and `asom lan confirm <id>` for YOUR home network (Wi-Fi or Ethernet). On Windows and macOS do this in `asom-node --interactive` or the Compose app. Phones: Devices > enable mesh > confirm this network.

**Expected.** The listener stays closed until you confirm. After confirming, `asom mesh status` shows the confirmed network and `listener: closed` until lending or a pairing window opens. A cellular or VPN-less public network cannot be confirmed.

**Evidence to paste.** `asom mesh status` output

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.03 The listener gate of the OS

**Steps.** SURFACE: run the line `asom.exe mesh firewall --type lan` (or `--type wireless`) PRINTS, once, in an ADMINISTRATOR terminal (`profile=private`, `interfacetype=`). Set the network to Private. MAC: allow asom-node on the "local network" prompt the first time it dials or listens. Linux: `asom doctor` prints the nftables rule; apply it yourself (`asom doctor --rule-only | sudo nft -f -`), then `asom doctor` says `rule present`.

**Expected.** SURFACE: before the rule the node says `host gate: CLOSED (...)` and no listener opens; after it, the listener opens for lending. MAC: one prompt, no Bonjour entry. Linux: `weak-host exposure: rule absent` becomes `rule present`; from a machine on ANOTHER network a connect to the mesh port is refused.

**Evidence to paste.** the printed rule, `asom mesh status`, `asom doctor` before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.04 Pair every pair of devices

**Steps.** On X: `asom pair show` (desktop: a terminal QR and a link; phone: Devices > Pair > show a QR). On Y: scan the QR with the phone, or paste the link (`asom pair join '<link>'`, or the desktop app's paste field). Y shows a 6-digit code; type it on X when asked. Phone-phone and desktop-phone by QR; headless DEBIAN by the terminal QR or the link over ssh; desktop-desktop by paste.

**Expected.** Both sides end PAIRED and each lists the other `(self-reported)` with a tag. Pairing needs both devices on the confirmed network. The pairing window closes after 120 s.

**Evidence to paste.** `asom peers` on both ends of at least one phone pair and one desktop pair

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.05 A wrong code is refused

**Steps.** Start a pairing and type a WRONG 6-digit code three times.

**Expected.** Pairing fails on both devices; `asom peers` still shows no paired device; the ledger shows PAIRING rows and no peer row.

**Evidence to paste.** the refusal text, `asom peers`

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.06 Grants and manifest view-first

**Steps.** On each lender: `asom peers grant <requester tag> --scopes infer,state`; on each requester: `asom peers grant <lender tag> --route on`. Then `asom manifest show` and `asom manifest share <tag>`: the body is shown first and shared only after you confirm that exact body.

**Expected.** Nothing is shared before the grant. `manifest share` shows the body digest and asks first. (A node with no verify-run result says `MANIFEST_UNAVAILABLE`: S4 fills the manifest.)

**Evidence to paste.** the prompts as printed

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.07 A key on ONE desktop and ONE phone only

**Steps.** `asom keys add <provider>` on the one desktop (typed at the node's terminal, never as an argument), the key in the phone's Keys tab. Do not add it anywhere else. Use a throwaway key or a real one you accept spending.

**Expected.** `asom keys list` shows the NAME only. Another paired device cannot read it or ask for it. Requests that go to the cloud show `egress: cloud` in that device's ledger and in no other's.

**Evidence to paste.** `asom keys list`; the ledgers of two other devices show no cloud row

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.08 Advisor on one node, on and off

**Steps.** Download a small instruct model. `asom advisor on <model id>`; run 5 minutes of load (S3.10); `asom advisor off`; run 5 minutes again. Compare `adviceCode` counts in `asom-loadgen report` (or the route log) and the p95.

**Expected.** With the advisor on, terminal rows carry adviceCodes other than `none` (followed, partly-followed, clamped, rejected-invalid, stale, timeout, unavailable); with it off, only `none`. The advised order never leaves the router's bounds; the executed plan is the router's. Where the device cannot host a second engine the state is `unavailable`.

**Evidence to paste.** the two reports' `adviceByCode`

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.09 Lending on

**Steps.** `asom lend on` (answer y); phones: Lend toggle (and "while charging" if you want it). Check `asom mesh status`.

**Expected.** SERVING with the listener `OPEN (lending)`; with lending off the listener is closed again. A phone pauses lending when it is not charging if you chose that.

**Evidence to paste.** `asom mesh status` on each lender

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.12 Close a laptop lid

**Steps.** Lend from the laptop during load, close the lid for one minute, open it.

**Expected.** The laptop is not used while asleep (its requests fail over); after wake it re-announces itself and is used again once lending is on. The node never holds the machine awake against your power settings except while it is serving (keep-awake is on while SERVING).

**Evidence to paste.** the requester's ledger rows around the sleep

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.14 DHCP renewal or an address change

**Steps.** Change a lender's address on the same network (renew the lease, or set a new static address inside the same subnet). Do NOT touch the other device.

**Expected.** The lender's next HELLO to a requester carries the new endpoint and the requester dials it, or you add the new address by hand in Devices > endpoints (there is NO mDNS locate in S3). Requests reach the lender again without re-pairing and without reconfirming the network (the interface binding survives an address change).

**Evidence to paste.** the requester's DIAL rows (`addrSource`: hello or user) before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.16 Revoke

**Steps.** On X: `asom peers revoke <tag of Y>` during load.

**Expected.** X places nothing on Y from then on; Y's next frame to X is refused; Y shows X as revoked or forgotten. No new rows against Y other than REVOCATION and refused-inbound counts.

**Evidence to paste.** X's ledger after the revoke, `asom peers` on both

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.19 Heat and battery (notes, no claims)

**Steps.** During S3.10 note the device temperature by touch or the OS's thermal readout and the battery percentage at start and end of a 30-minute lending run.

**Expected.** Notes only. Do not state a power or heat figure in any document from these.

**Evidence to paste.** the numbers you read, with the device and ambient conditions

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-MAC.20 Export ledgers and run the checkers

**Steps.** On each desktop: `asom ledger export <dir>/ledger.jsonl`, `asom mesh trace export <dir>/trace.jsonl`, and write `<dir>/identity.json` as `{\"name\":\"<name>\",\"tag\":\"<its tag from asom mesh status>\"}`. Phones: the Ledger tab's export (the share sheet, view-first). Put every device's directory under `run/nodes/`. Then `asom-loadgen report --run run --out report.json` and `python3 -I tools/mesh/join_ledgers.py run --compare report.json`.

**Expected.** Both checkers print the same case and violation counts for L-L14, L-L16, L-L17 and L-L18; joins are complete except for sessions a killed node never closed; no row holds a key or prompt text.

**Evidence to paste.** the two outputs

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## SURFACE: Windows Surface Laptop (x64 or arm64)

### DV-S3-SURFACE.01 Install the UNSIGNED artifact

**Steps.** Download the artifact for the device (docs/s3/INSTALL.md), clear the first-run warning that OS shows for unsigned software, start the app or node. Record the build sha (`asom-node --version`, Settings > About, or the APK's About screen).

**Expected.** The app or node starts. `asom-node --version` prints `UNSIGNED, not for release`. Nothing listens yet: `ss -ltn` (Linux), `netstat -an` (Windows, macOS) show no mesh port.

**Evidence to paste.** version output, the warning you cleared (screenshot path)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.02 Mesh enable and LAN confirm

**Steps.** `asom mesh enable` (answer y), then `asom lan confirm` to list networks and `asom lan confirm <id>` for YOUR home network (Wi-Fi or Ethernet). On Windows and macOS do this in `asom-node --interactive` or the Compose app. Phones: Devices > enable mesh > confirm this network.

**Expected.** The listener stays closed until you confirm. After confirming, `asom mesh status` shows the confirmed network and `listener: closed` until lending or a pairing window opens. A cellular or VPN-less public network cannot be confirmed.

**Evidence to paste.** `asom mesh status` output

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.03 The listener gate of the OS

**Steps.** SURFACE: run the line `asom.exe mesh firewall --type lan` (or `--type wireless`) PRINTS, once, in an ADMINISTRATOR terminal (`profile=private`, `interfacetype=`). Set the network to Private. MAC: allow asom-node on the "local network" prompt the first time it dials or listens. Linux: `asom doctor` prints the nftables rule; apply it yourself (`asom doctor --rule-only | sudo nft -f -`), then `asom doctor` says `rule present`.

**Expected.** SURFACE: before the rule the node says `host gate: CLOSED (...)` and no listener opens; after it, the listener opens for lending. MAC: one prompt, no Bonjour entry. Linux: `weak-host exposure: rule absent` becomes `rule present`; from a machine on ANOTHER network a connect to the mesh port is refused.

**Evidence to paste.** the printed rule, `asom mesh status`, `asom doctor` before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.04 Pair every pair of devices

**Steps.** On X: `asom pair show` (desktop: a terminal QR and a link; phone: Devices > Pair > show a QR). On Y: scan the QR with the phone, or paste the link (`asom pair join '<link>'`, or the desktop app's paste field). Y shows a 6-digit code; type it on X when asked. Phone-phone and desktop-phone by QR; headless DEBIAN by the terminal QR or the link over ssh; desktop-desktop by paste.

**Expected.** Both sides end PAIRED and each lists the other `(self-reported)` with a tag. Pairing needs both devices on the confirmed network. The pairing window closes after 120 s.

**Evidence to paste.** `asom peers` on both ends of at least one phone pair and one desktop pair

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.06 Grants and manifest view-first

**Steps.** On each lender: `asom peers grant <requester tag> --scopes infer,state`; on each requester: `asom peers grant <lender tag> --route on`. Then `asom manifest show` and `asom manifest share <tag>`: the body is shown first and shared only after you confirm that exact body.

**Expected.** Nothing is shared before the grant. `manifest share` shows the body digest and asks first. (A node with no verify-run result says `MANIFEST_UNAVAILABLE`: S4 fills the manifest.)

**Evidence to paste.** the prompts as printed

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.09 Lending on

**Steps.** `asom lend on` (answer y); phones: Lend toggle (and "while charging" if you want it). Check `asom mesh status`.

**Expected.** SERVING with the listener `OPEN (lending)`; with lending off the listener is closed again. A phone pauses lending when it is not charging if you chose that.

**Evidence to paste.** `asom mesh status` on each lender

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.12 Close a laptop lid

**Steps.** Lend from the laptop during load, close the lid for one minute, open it.

**Expected.** The laptop is not used while asleep (its requests fail over); after wake it re-announces itself and is used again once lending is on. The node never holds the machine awake against your power settings except while it is serving (keep-awake is on while SERVING).

**Evidence to paste.** the requester's ledger rows around the sleep

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.16 Revoke

**Steps.** On X: `asom peers revoke <tag of Y>` during load.

**Expected.** X places nothing on Y from then on; Y's next frame to X is refused; Y shows X as revoked or forgotten. No new rows against Y other than REVOCATION and refused-inbound counts.

**Evidence to paste.** X's ledger after the revoke, `asom peers` on both

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.19 Heat and battery (notes, no claims)

**Steps.** During S3.10 note the device temperature by touch or the OS's thermal readout and the battery percentage at start and end of a 30-minute lending run.

**Expected.** Notes only. Do not state a power or heat figure in any document from these.

**Evidence to paste.** the numbers you read, with the device and ambient conditions

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.20 Export ledgers and run the checkers

**Steps.** On each desktop: `asom ledger export <dir>/ledger.jsonl`, `asom mesh trace export <dir>/trace.jsonl`, and write `<dir>/identity.json` as `{\"name\":\"<name>\",\"tag\":\"<its tag from asom mesh status>\"}`. Phones: the Ledger tab's export (the share sheet, view-first). Put every device's directory under `run/nodes/`. Then `asom-loadgen report --run run --out report.json` and `python3 -I tools/mesh/join_ledgers.py run --compare report.json`.

**Expected.** Both checkers print the same case and violation counts for L-L14, L-L16, L-L17 and L-L18; joins are complete except for sessions a killed node never closed; no row holds a key or prompt text.

**Evidence to paste.** the two outputs

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-SURFACE.21 Owner facts (OD-S3-11)

**Steps.** DEBIAN: `cat /etc/debian_version` and `ldd --version | head -1`. SURFACE: Settings > System > About > System type. Try `sudo apt install ./asom-desktop_*.deb` and then start a model if the Debian is older than 13.

**Expected.** Record the Debian version, its glibc and whether `apt install` and the engine load worked (the engine library needs glibc 2.39 or newer; Debian 12 has 2.36, which `mesh-e2e.yml` only PROBES). Record the Surface's architecture and which MSI you installed.

**Evidence to paste.** the three lines

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## PHONE: Android phones (repeat per phone)

### DV-S3-PHONE.01 Install the UNSIGNED artifact

**Steps.** Download the artifact for the device (docs/s3/INSTALL.md), clear the first-run warning that OS shows for unsigned software, start the app or node. Record the build sha (`asom-node --version`, Settings > About, or the APK's About screen).

**Expected.** The app or node starts. `asom-node --version` prints `UNSIGNED, not for release`. Nothing listens yet: `ss -ltn` (Linux), `netstat -an` (Windows, macOS) show no mesh port.

**Evidence to paste.** version output, the warning you cleared (screenshot path)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.02 Mesh enable and LAN confirm

**Steps.** `asom mesh enable` (answer y), then `asom lan confirm` to list networks and `asom lan confirm <id>` for YOUR home network (Wi-Fi or Ethernet). On Windows and macOS do this in `asom-node --interactive` or the Compose app. Phones: Devices > enable mesh > confirm this network.

**Expected.** The listener stays closed until you confirm. After confirming, `asom mesh status` shows the confirmed network and `listener: closed` until lending or a pairing window opens. A cellular or VPN-less public network cannot be confirmed.

**Evidence to paste.** `asom mesh status` output

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.04 Pair every pair of devices

**Steps.** On X: `asom pair show` (desktop: a terminal QR and a link; phone: Devices > Pair > show a QR). On Y: scan the QR with the phone, or paste the link (`asom pair join '<link>'`, or the desktop app's paste field). Y shows a 6-digit code; type it on X when asked. Phone-phone and desktop-phone by QR; headless DEBIAN by the terminal QR or the link over ssh; desktop-desktop by paste.

**Expected.** Both sides end PAIRED and each lists the other `(self-reported)` with a tag. Pairing needs both devices on the confirmed network. The pairing window closes after 120 s.

**Evidence to paste.** `asom peers` on both ends of at least one phone pair and one desktop pair

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.05 A wrong code is refused

**Steps.** Start a pairing and type a WRONG 6-digit code three times.

**Expected.** Pairing fails on both devices; `asom peers` still shows no paired device; the ledger shows PAIRING rows and no peer row.

**Evidence to paste.** the refusal text, `asom peers`

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.06 Grants and manifest view-first

**Steps.** On each lender: `asom peers grant <requester tag> --scopes infer,state`; on each requester: `asom peers grant <lender tag> --route on`. Then `asom manifest show` and `asom manifest share <tag>`: the body is shown first and shared only after you confirm that exact body.

**Expected.** Nothing is shared before the grant. `manifest share` shows the body digest and asks first. (A node with no verify-run result says `MANIFEST_UNAVAILABLE`: S4 fills the manifest.)

**Evidence to paste.** the prompts as printed

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.07 A key on ONE desktop and ONE phone only

**Steps.** `asom keys add <provider>` on the one desktop (typed at the node's terminal, never as an argument), the key in the phone's Keys tab. Do not add it anywhere else. Use a throwaway key or a real one you accept spending.

**Expected.** `asom keys list` shows the NAME only. Another paired device cannot read it or ask for it. Requests that go to the cloud show `egress: cloud` in that device's ledger and in no other's.

**Evidence to paste.** `asom keys list`; the ledgers of two other devices show no cloud row

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.09 Lending on

**Steps.** `asom lend on` (answer y); phones: Lend toggle (and "while charging" if you want it). Check `asom mesh status`.

**Expected.** SERVING with the listener `OPEN (lending)`; with lending off the listener is closed again. A phone pauses lending when it is not charging if you chose that.

**Evidence to paste.** `asom mesh status` on each lender

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.10 30 minutes of sustained load from two requesters and a phone burst

**Steps.** On DEBIAN and one ARCH box, at the same time: `asom-loadgen run --profile builtin:sustained --duration 1800 --seed 1 --node-name <name> --out run/nodes/<name>` (use a different seed on each). On PHONE-1 press "Mesh test burst" five times at one-minute spacing. Keep every lender lending.

**Expected.** Requests are spread over the lenders; the loadgen prints `run done: ... ok=N failed=M`. Record any failed request with its `error`.

**Evidence to paste.** the loadgen summary lines; `run.json`; the phone's burst result screen

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.13 Unplug a phone lender

**Steps.** Lend "while charging" from a phone, run load, unplug it.

**Expected.** The phone stops lending at once (the listener closes); requests go elsewhere; plugging it back in resumes lending after you reconfirm the network if Android asks (S3.15).

**Evidence to paste.** the phone's lend state before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.15 Android: reconnect Wi-Fi

**Steps.** Turn Wi-Fi off and on, or move to another access point of the same network, while lending.

**Expected.** The listener stays CLOSED until you reconfirm the network with one tap (the Android fingerprint is weak, so a new Network handle always asks again). After the tap it opens.

**Evidence to paste.** the Devices screen before and after the tap

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.19 Heat and battery (notes, no claims)

**Steps.** During S3.10 note the device temperature by touch or the OS's thermal readout and the battery percentage at start and end of a 30-minute lending run.

**Expected.** Notes only. Do not state a power or heat figure in any document from these.

**Evidence to paste.** the numbers you read, with the device and ambient conditions

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-PHONE.20 Export ledgers and run the checkers

**Steps.** On each desktop: `asom ledger export <dir>/ledger.jsonl`, `asom mesh trace export <dir>/trace.jsonl`, and write `<dir>/identity.json` as `{\"name\":\"<name>\",\"tag\":\"<its tag from asom mesh status>\"}`. Phones: the Ledger tab's export (the share sheet, view-first). Put every device's directory under `run/nodes/`. Then `asom-loadgen report --run run --out report.json` and `python3 -I tools/mesh/join_ledgers.py run --compare report.json`.

**Expected.** Both checkers print the same case and violation counts for L-L14, L-L16, L-L17 and L-L18; joins are complete except for sessions a killed node never closed; no row holds a key or prompt text.

**Evidence to paste.** the two outputs

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## DEBIAN: Headless Debian (the .deb, CLI only)

### DV-S3-DEBIAN.01 Install the UNSIGNED artifact

**Steps.** Download the artifact for the device (docs/s3/INSTALL.md), clear the first-run warning that OS shows for unsigned software, start the app or node. Record the build sha (`asom-node --version`, Settings > About, or the APK's About screen).

**Expected.** The app or node starts. `asom-node --version` prints `UNSIGNED, not for release`. Nothing listens yet: `ss -ltn` (Linux), `netstat -an` (Windows, macOS) show no mesh port.

**Evidence to paste.** version output, the warning you cleared (screenshot path)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.02 Mesh enable and LAN confirm

**Steps.** `asom mesh enable` (answer y), then `asom lan confirm` to list networks and `asom lan confirm <id>` for YOUR home network (Wi-Fi or Ethernet). On Windows and macOS do this in `asom-node --interactive` or the Compose app. Phones: Devices > enable mesh > confirm this network.

**Expected.** The listener stays closed until you confirm. After confirming, `asom mesh status` shows the confirmed network and `listener: closed` until lending or a pairing window opens. A cellular or VPN-less public network cannot be confirmed.

**Evidence to paste.** `asom mesh status` output

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.03 The listener gate of the OS

**Steps.** SURFACE: run the line `asom.exe mesh firewall --type lan` (or `--type wireless`) PRINTS, once, in an ADMINISTRATOR terminal (`profile=private`, `interfacetype=`). Set the network to Private. MAC: allow asom-node on the "local network" prompt the first time it dials or listens. Linux: `asom doctor` prints the nftables rule; apply it yourself (`asom doctor --rule-only | sudo nft -f -`), then `asom doctor` says `rule present`.

**Expected.** SURFACE: before the rule the node says `host gate: CLOSED (...)` and no listener opens; after it, the listener opens for lending. MAC: one prompt, no Bonjour entry. Linux: `weak-host exposure: rule absent` becomes `rule present`; from a machine on ANOTHER network a connect to the mesh port is refused.

**Evidence to paste.** the printed rule, `asom mesh status`, `asom doctor` before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.04 Pair every pair of devices

**Steps.** On X: `asom pair show` (desktop: a terminal QR and a link; phone: Devices > Pair > show a QR). On Y: scan the QR with the phone, or paste the link (`asom pair join '<link>'`, or the desktop app's paste field). Y shows a 6-digit code; type it on X when asked. Phone-phone and desktop-phone by QR; headless DEBIAN by the terminal QR or the link over ssh; desktop-desktop by paste.

**Expected.** Both sides end PAIRED and each lists the other `(self-reported)` with a tag. Pairing needs both devices on the confirmed network. The pairing window closes after 120 s.

**Evidence to paste.** `asom peers` on both ends of at least one phone pair and one desktop pair

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.09 Lending on

**Steps.** `asom lend on` (answer y); phones: Lend toggle (and "while charging" if you want it). Check `asom mesh status`.

**Expected.** SERVING with the listener `OPEN (lending)`; with lending off the listener is closed again. A phone pauses lending when it is not charging if you chose that.

**Evidence to paste.** `asom mesh status` on each lender

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.10 30 minutes of sustained load from two requesters and a phone burst

**Steps.** On DEBIAN and one ARCH box, at the same time: `asom-loadgen run --profile builtin:sustained --duration 1800 --seed 1 --node-name <name> --out run/nodes/<name>` (use a different seed on each). On PHONE-1 press "Mesh test burst" five times at one-minute spacing. Keep every lender lending.

**Expected.** Requests are spread over the lenders; the loadgen prints `run done: ... ok=N failed=M`. Record any failed request with its `error`.

**Evidence to paste.** the loadgen summary lines; `run.json`; the phone's burst result screen

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.11 Kill -9 a lender

**Steps.** While S3.10 runs: `pkill -9 -f asom-node` on one lender (or kill the app).

**Expected.** Requests in flight on it are interrupted or fail over (the response carries `X-Asom-Failover: peer-unavailable` or `peer-lost`); the load continues on the others. Restart it and run `asom lend on`: it is used again within a minute.

**Evidence to paste.** the loadgen results around the kill (`failover`, `interrupted`), the lender's ledger

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.14 DHCP renewal or an address change

**Steps.** Change a lender's address on the same network (renew the lease, or set a new static address inside the same subnet). Do NOT touch the other device.

**Expected.** The lender's next HELLO to a requester carries the new endpoint and the requester dials it, or you add the new address by hand in Devices > endpoints (there is NO mDNS locate in S3). Requests reach the lender again without re-pairing and without reconfirming the network (the interface binding survives an address change).

**Evidence to paste.** the requester's DIAL rows (`addrSource`: hello or user) before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.16 Revoke

**Steps.** On X: `asom peers revoke <tag of Y>` during load.

**Expected.** X places nothing on Y from then on; Y's next frame to X is refused; Y shows X as revoked or forgotten. No new rows against Y other than REVOCATION and refused-inbound counts.

**Evidence to paste.** X's ledger after the revoke, `asom peers` on both

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.18 30 minutes of quiescence

**Steps.** Leave the mesh enabled and the network confirmed, lending ON on the lenders and no caller anywhere, for 30 minutes; capture on ARCH-1 as in S3.17.

**Expected.** ZERO packets between the nodes in the window (a node starts no connection unless a request, an open peer screen, an owner action or a finishing attempt asks it to).

**Evidence to paste.** the capture's packet count for the window

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.20 Export ledgers and run the checkers

**Steps.** On each desktop: `asom ledger export <dir>/ledger.jsonl`, `asom mesh trace export <dir>/trace.jsonl`, and write `<dir>/identity.json` as `{\"name\":\"<name>\",\"tag\":\"<its tag from asom mesh status>\"}`. Phones: the Ledger tab's export (the share sheet, view-first). Put every device's directory under `run/nodes/`. Then `asom-loadgen report --run run --out report.json` and `python3 -I tools/mesh/join_ledgers.py run --compare report.json`.

**Expected.** Both checkers print the same case and violation counts for L-L14, L-L16, L-L17 and L-L18; joins are complete except for sessions a killed node never closed; no row holds a key or prompt text.

**Evidence to paste.** the two outputs

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-DEBIAN.21 Owner facts (OD-S3-11)

**Steps.** DEBIAN: `cat /etc/debian_version` and `ldd --version | head -1`. SURFACE: Settings > System > About > System type. Try `sudo apt install ./asom-desktop_*.deb` and then start a model if the Debian is older than 13.

**Expected.** Record the Debian version, its glibc and whether `apt install` and the engine load worked (the engine library needs glibc 2.39 or newer; Debian 12 has 2.36, which `mesh-e2e.yml` only PROBES). Record the Surface's architecture and which MSI you installed.

**Evidence to paste.** the three lines

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## ARCH: Two Arch Linux KDE desktops (node plus Linux UI)

### DV-S3-ARCH.01 Install the UNSIGNED artifact

**Steps.** Download the artifact for the device (docs/s3/INSTALL.md), clear the first-run warning that OS shows for unsigned software, start the app or node. Record the build sha (`asom-node --version`, Settings > About, or the APK's About screen).

**Expected.** The app or node starts. `asom-node --version` prints `UNSIGNED, not for release`. Nothing listens yet: `ss -ltn` (Linux), `netstat -an` (Windows, macOS) show no mesh port.

**Evidence to paste.** version output, the warning you cleared (screenshot path)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.02 Mesh enable and LAN confirm

**Steps.** `asom mesh enable` (answer y), then `asom lan confirm` to list networks and `asom lan confirm <id>` for YOUR home network (Wi-Fi or Ethernet). On Windows and macOS do this in `asom-node --interactive` or the Compose app. Phones: Devices > enable mesh > confirm this network.

**Expected.** The listener stays closed until you confirm. After confirming, `asom mesh status` shows the confirmed network and `listener: closed` until lending or a pairing window opens. A cellular or VPN-less public network cannot be confirmed.

**Evidence to paste.** `asom mesh status` output

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.03 The listener gate of the OS

**Steps.** SURFACE: run the line `asom.exe mesh firewall --type lan` (or `--type wireless`) PRINTS, once, in an ADMINISTRATOR terminal (`profile=private`, `interfacetype=`). Set the network to Private. MAC: allow asom-node on the "local network" prompt the first time it dials or listens. Linux: `asom doctor` prints the nftables rule; apply it yourself (`asom doctor --rule-only | sudo nft -f -`), then `asom doctor` says `rule present`.

**Expected.** SURFACE: before the rule the node says `host gate: CLOSED (...)` and no listener opens; after it, the listener opens for lending. MAC: one prompt, no Bonjour entry. Linux: `weak-host exposure: rule absent` becomes `rule present`; from a machine on ANOTHER network a connect to the mesh port is refused.

**Evidence to paste.** the printed rule, `asom mesh status`, `asom doctor` before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.04 Pair every pair of devices

**Steps.** On X: `asom pair show` (desktop: a terminal QR and a link; phone: Devices > Pair > show a QR). On Y: scan the QR with the phone, or paste the link (`asom pair join '<link>'`, or the desktop app's paste field). Y shows a 6-digit code; type it on X when asked. Phone-phone and desktop-phone by QR; headless DEBIAN by the terminal QR or the link over ssh; desktop-desktop by paste.

**Expected.** Both sides end PAIRED and each lists the other `(self-reported)` with a tag. Pairing needs both devices on the confirmed network. The pairing window closes after 120 s.

**Evidence to paste.** `asom peers` on both ends of at least one phone pair and one desktop pair

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.06 Grants and manifest view-first

**Steps.** On each lender: `asom peers grant <requester tag> --scopes infer,state`; on each requester: `asom peers grant <lender tag> --route on`. Then `asom manifest show` and `asom manifest share <tag>`: the body is shown first and shared only after you confirm that exact body.

**Expected.** Nothing is shared before the grant. `manifest share` shows the body digest and asks first. (A node with no verify-run result says `MANIFEST_UNAVAILABLE`: S4 fills the manifest.)

**Evidence to paste.** the prompts as printed

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.08 Advisor on one node, on and off

**Steps.** Download a small instruct model. `asom advisor on <model id>`; run 5 minutes of load (S3.10); `asom advisor off`; run 5 minutes again. Compare `adviceCode` counts in `asom-loadgen report` (or the route log) and the p95.

**Expected.** With the advisor on, terminal rows carry adviceCodes other than `none` (followed, partly-followed, clamped, rejected-invalid, stale, timeout, unavailable); with it off, only `none`. The advised order never leaves the router's bounds; the executed plan is the router's. Where the device cannot host a second engine the state is `unavailable`.

**Evidence to paste.** the two reports' `adviceByCode`

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.09 Lending on

**Steps.** `asom lend on` (answer y); phones: Lend toggle (and "while charging" if you want it). Check `asom mesh status`.

**Expected.** SERVING with the listener `OPEN (lending)`; with lending off the listener is closed again. A phone pauses lending when it is not charging if you chose that.

**Evidence to paste.** `asom mesh status` on each lender

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.10 30 minutes of sustained load from two requesters and a phone burst

**Steps.** On DEBIAN and one ARCH box, at the same time: `asom-loadgen run --profile builtin:sustained --duration 1800 --seed 1 --node-name <name> --out run/nodes/<name>` (use a different seed on each). On PHONE-1 press "Mesh test burst" five times at one-minute spacing. Keep every lender lending.

**Expected.** Requests are spread over the lenders; the loadgen prints `run done: ... ok=N failed=M`. Record any failed request with its `error`.

**Evidence to paste.** the loadgen summary lines; `run.json`; the phone's burst result screen

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.11 Kill -9 a lender

**Steps.** While S3.10 runs: `pkill -9 -f asom-node` on one lender (or kill the app).

**Expected.** Requests in flight on it are interrupted or fail over (the response carries `X-Asom-Failover: peer-unavailable` or `peer-lost`); the load continues on the others. Restart it and run `asom lend on`: it is used again within a minute.

**Evidence to paste.** the loadgen results around the kill (`failover`, `interrupted`), the lender's ledger

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.14 DHCP renewal or an address change

**Steps.** Change a lender's address on the same network (renew the lease, or set a new static address inside the same subnet). Do NOT touch the other device.

**Expected.** The lender's next HELLO to a requester carries the new endpoint and the requester dials it, or you add the new address by hand in Devices > endpoints (there is NO mDNS locate in S3). Requests reach the lender again without re-pairing and without reconfirming the network (the interface binding survives an address change).

**Evidence to paste.** the requester's DIAL rows (`addrSource`: hello or user) before and after

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.16 Revoke

**Steps.** On X: `asom peers revoke <tag of Y>` during load.

**Expected.** X places nothing on Y from then on; Y's next frame to X is refused; Y shows X as revoked or forgotten. No new rows against Y other than REVOCATION and refused-inbound counts.

**Evidence to paste.** X's ledger after the revoke, `asom peers` on both

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.17 tcpdump on an Arch box

**Steps.** `sudo tcpdump -i <iface> -nn 'ip and (tcp or udp)' -w arch1.pcap` during S3.10, then `tcpdump -nn -r arch1.pcap | awk '{print $3,$5}' | sort | uniq -c | sort -rn | head`.

**Expected.** Only TCP between your own devices on the mesh port (11436 by default); no UDP 5353; nothing to any other address. The capture shows flow shape only (the payload is TLS 1.3).

**Evidence to paste.** the summary lines

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.18 30 minutes of quiescence

**Steps.** Leave the mesh enabled and the network confirmed, lending ON on the lenders and no caller anywhere, for 30 minutes; capture on ARCH-1 as in S3.17.

**Expected.** ZERO packets between the nodes in the window (a node starts no connection unless a request, an open peer screen, an owner action or a finishing attempt asks it to).

**Evidence to paste.** the capture's packet count for the window

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.19 Heat and battery (notes, no claims)

**Steps.** During S3.10 note the device temperature by touch or the OS's thermal readout and the battery percentage at start and end of a 30-minute lending run.

**Expected.** Notes only. Do not state a power or heat figure in any document from these.

**Evidence to paste.** the numbers you read, with the device and ambient conditions

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S3-ARCH.20 Export ledgers and run the checkers

**Steps.** On each desktop: `asom ledger export <dir>/ledger.jsonl`, `asom mesh trace export <dir>/trace.jsonl`, and write `<dir>/identity.json` as `{\"name\":\"<name>\",\"tag\":\"<its tag from asom mesh status>\"}`. Phones: the Ledger tab's export (the share sheet, view-first). Put every device's directory under `run/nodes/`. Then `asom-loadgen report --run run --out report.json` and `python3 -I tools/mesh/join_ledgers.py run --compare report.json`.

**Expected.** Both checkers print the same case and violation counts for L-L14, L-L16, L-L17 and L-L18; joins are complete except for sessions a killed node never closed; no row holds a key or prompt text.

**Evidence to paste.** the two outputs

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## What the hosted CI run does and does not tell you

`.github/workflows/mesh-e2e.yml` runs five REAL nodes in Docker on an isolated bridge (Debian 13 from the `.deb`, Arch from the tarball, Ubuntu 24.04 x3 including a slow node and a labelled test slow lender), three-node jobs on Windows and macOS, and the two ledger checkers.
It is VIRTUALIZED - NOT DEVICE EVIDENCE. It shows that the code pairs, routes, fails over, recovers from an address change, revokes and stays silent when idle on those operating systems under that load.
It cannot show anything about a phone, a Surface, a Mac's real radios, your router, your battery or your heat. Its `fleet_assert.py` lines say, one by one, which check passed, failed or is BLOCKED and why
(`docs/s3/FLEET.md`). The test-only fleet kit (frame tap) and the scripted slow lender exist only in that CI image, never in an artifact you install.
