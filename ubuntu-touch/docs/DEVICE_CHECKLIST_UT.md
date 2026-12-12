# Device checklist for Ubuntu Touch (owner, NEEDS-DEVICE-VALIDATION)

Every item below is **open** until the owner runs it on a real device and writes the result here. Nothing in the repository, and
nothing a CI job prints, closes any of them. Device: a Fairphone 4 or 5, a Volla phone or a Volla Tablet on Ubuntu Touch 24.04-2.x
(24.04-1.x for DV-UT02). Source: `docs/design/mesh/platforms/ubuntu-touch.md` section 9. Result column: `open` until filled.

Setup once: install the click by `clickable install` over adb (or `pkcon install-local --allow-untrusted <file>` from Terminal or
SSH). It is UNSIGNED and not for release. For the SSH steps enable SSH under Developer Mode.

| ID | Check | Exact method | Expect | Result |
|---|---|---|---|---|
| **DV-UT01** | **S-UT1: the JVM self-test under real confinement** (`UT0.6`) | Install the click, open asom, tap **Run self-test** on the Status screen. Then over SSH: `sudo dmesg \| grep 'apparmor="DENIED"' \| grep xyz.mdhv.asom.ut` | A self-test block that begins `self-test: ok` (TLS 1.3, ALPN, vectors M01 105 / M02 18 / M03 71, ledger appends, RSS). No denial that breaks it; list the others. If it fails: `BLOCKED(S-UT1: <denial or crash>)` and UT-D2 moves to the Rust fallback | open |
| DV-UT02 | A 24.04-1.x click on a 24.04-2.x device | Install and launch on a 2.x device; `click list \| grep asom` | installs and starts (assumption UA02) | open |
| DV-UT03 | The JVM child freezes with the app | Start asom, switch to another app, then `ps -o pid,stat,cmd -C java` over SSH | state `T` within about 2 s | open |
| DV-UT04 | The state change is delivered before SIGSTOP (UA03) | Compare the node's `interrupted` state and the moment of DV-UT03 with a timestamped log (`journalctl` or the app's status line) | `lifecycle` arrives before the stop; if not, the node's watchdog covered it | open |
| DV-UT05 | `keepDisplayOn` during a stream (UA04) | With a UT-1 requester (later) and a desktop lender, stream for 3 minutes without touching the screen. UT-0 has no requester, so this item waits for UT-1 | the screen stays on; releases within about 1 s of the end | open |
| DV-UT06 | Windowed mode and the lock screen (UA17, L-UT3) | A tablet with keyboard and touchpad; lock the screen mid-session | the node treats it as locked (no new dials); see ERR-UT-FSM-5 | open |
| DV-UT07 | Quiescence | 30 minutes with asom open on Status and the overlay **off**; capture at the gateway. Positive control: open Peers, expect a SYN within 5 s | zero SYNs to peer addresses while idle. With an overlay on, an on-device capture is needed or this stays open | open (UT-1) |
| DV-UT08 | A 20-request script to a lender; both ledgers exported and joined; `ss -ltnup` on the phone | SSH | no asom socket | open (UT-1) |
| DV-UT09 | Overlay interface and `peerPath` | `ip -br addr`, row values | `tailscale0` is `overlay`, `wlan0` is `lan` | open (UT-1) |
| DV-UT10 | Metered detection | cellular data on, Wi-Fi off | no dial | open (UT-1) |
| DV-UT11 | Key-file readability from Terminal (the stated limit) | Terminal: `stat ~/.local/share/xyz.mdhv.asom.ut/identity/nik.p8` | readable by the user: the limit is real and is stated in the app | open (UT-1) |
| DV-UT12 | Firewall state | `sudo nft list ruleset; sudo iptables -S` | record it | open |
| DV-UT13 | Install-path signature enforcement | install a click with a corrupted debsig, if any | record it | open |
| DV-UT14 | Libertine spike | in a Libertine noble container: `asom-node --self-test` | record it | open |
| DV-UT15 | No peer label on loopback (UA18) | a test program: `SO_PEERSEC` on an accepted loopback socket | nothing or `unconfined` | open |
| DV-UT16 | UT-2 only: listener bound to the Wi-Fi address while frontmost | as M1's W08 | as M1 | open (UT-2) |

Also record on the first run (not gates): the size of the installed click, the JVM's start time cold and warm, the RSS the self-test
prints against the 100 to 180 MB estimate (UA11), and whether the Status screen's About block shows the two checksums.

## S2: one-click models and local answers (DV-UT-S2, owner, NEEDS-DEVICE-VALIDATION)

Package s2-ubuntu-touch. The click must be the one built with the llama.cpp engine (`ubuntu-touch-click-arm64-s2-UNSIGNED-not-for-release`).
**Device note (OD-3):** the OnePlus 6 on record runs Ubuntu Touch 20.04 and this click targets 24.04, so it is not a valid device for
these rows; they wait for a 24.04 device (Fairphone 4 or 5, Volla phone or tablet). No 20.04 build exists. Every row is **open**; no CI
run closes any of them: the arm64 runner's inference line is VIRTUALIZED - NOT DEVICE EVIDENCE (plain Ubuntu, not Lomiri, not click
confinement). Setup: Wi-Fi on, at least 1 GB free storage, asom open on the Models screen (the starter for this phone is `qwen3-0.6b`).

| ID | Check | Exact method | Expect | Result |
|---|---|---|---|---|
| DV-UT-S2-01 | One-click of `qwen3-0.6b` | Models screen, tap **Download** on `qwen3-0.6b`, read the consent screen (size, licence, hosts `huggingface.co` and `*.hf.co`, checksum source, free storage, the Wi-Fi note), tap **Download**, wait for "installed on this phone", tap **Check on this phone**, then Try: ask a question | the consent screen shows everything before any byte moves; the download completes with the progress bar; the check says "checked on this phone" with a tok/s figure; the answer streams, with LOCAL and "this device" | open |
| DV-UT-S2-02 | A ledger row exists before the transfer | Start the download, then at once open Ledger (or over SSH `cat ~/.local/share/xyz.mdhv.asom.ut/ledger/ledger.jsonl`) while the progress bar is still below 5 percent | at least one `egress: download` row for `huggingface.co` (status 302) is already there, and the CDN row appears when the body starts; no row is missing for any hop | open |
| DV-UT-S2-03 | A tampered file is refused | After DV-UT-S2-01, over SSH flip one byte of `~/.local/share/xyz.mdhv.asom.ut/models/qwen3-0.6b/weights.gguf`, then tap **Check on this phone** | "check failed: the file on disk does not match the pinned checksum"; the model stops being offered in Try (its `verified.json` is gone) | open |
| DV-UT-S2-04 | Airplane mode still answers | After DV-UT-S2-01, turn on airplane mode, open Try, ask a question | the answer streams with a tok/s figure; nothing goes to the ledger except one `egress: local` row; `ss -ltnup` on the phone shows no asom socket | open |
| DV-UT-S2-05 | The unfocused freeze stops generation cleanly | Start a long answer in Try (ask for a long story), then switch to another app within 3 seconds; over SSH `ps -o pid,stat,cmd -C java`, then return to asom | the JVM child is stopped (state `T`) while asom is not in front; on return the answer is shown as cut ("the app was paused, so the answer was cut"), the ledger has one `egress: local` row with status 499 for it, and asom answers the next question normally | open |
| DV-UT-S2-06 | Cancelling a download keeps what arrived | Start the download, tap **Cancel** at about 30 percent, then **Resume** | the cancel is immediate, the partial size is shown, Resume sends a `Range` request (a ledger row with status 206) and ends verified | open |
| DV-UT-S2-07 | The engine libraries are checked and found by confinement | Install the click; Status screen; over SSH `sudo dmesg \| grep 'apparmor="DENIED"' \| grep xyz.mdhv.asom.ut` after a Try | the Status screen says "Its libraries matched their checksum list before the node started" and names llama.cpp with a commit and backend; no denial for the engine libraries or the models folder | open |
| DV-UT-S2-08 | Memory and heat on the real phone | During a 2-minute Try with `qwen3-0.6b`, over SSH `free -m` and the thermal zones | record RSS, available memory and temperature; `MemAvailable` must stay positive (the engine refuses a load it cannot fit with MODEL_OOM, which the app shows in words) | open |
| DV-UT-S2-09 | Models that do not fit are not offered as downloads | Models screen on a phone with less memory than a catalogue row needs | the row says "does not fit this phone: ..." and its Download button is disabled | open |

## S3: pairing and borrowing (DV-UT-S3, NEEDS-DEVICE-VALIDATION)

Package s3-ubuntu-touch. **Ubuntu Touch is outside the owner's fleet (AD-11..AD-16)**: there is no owner device to run these on, so every row stays **open** until a 24.04 device
(Fairphone 4 or 5, Volla phone or tablet) and a lender of yours exist. No CI run closes any of them: the arm64 runner's pairing and borrow run is VIRTUALIZED - NOT DEVICE EVIDENCE (plain
Ubuntu on a VM, not Lomiri, not click confinement, not a phone's Wi-Fi). Setup: the click built by `ubuntu-touch-mesh.yml` (`ubuntu-touch-click-arm64-s3-UNSIGNED-not-for-release`), Wi-Fi on, a
desktop node of yours on the same Wi-Fi with a model installed (the desktop commands are in `desktop/docs/MESH_CLI.md`).

| ID | Check | Exact method | Expect | Result |
|---|---|---|---|---|
| DV-UT-S3-01 | A confined app can pair and listen on Wi-Fi for two minutes only | Devices screen: trust the Wi-Fi network, **Show code**; over SSH `ss -ltnp \| grep java` during the window and again 130 s later | during the window one LISTEN socket on the Wi-Fi address and port 11436 and nothing on 0.0.0.0; after it, none. If AppArmor refuses the bind, `sudo dmesg \| grep 'apparmor="DENIED"'` names it and the phone cannot be a D | open |
| DV-UT-S3-02 | The `networking` group is enough | After DV-UT-S3-01 and a borrow, `sudo dmesg \| grep 'apparmor="DENIED"' \| grep xyz.mdhv.asom.ut` | no denial for the listener, the dial or the model files; list any | open |
| DV-UT-S3-03 | Pair with a desktop: a wrong code is refused, the right one pairs | **Show code**; on the desktop `asom pair join "<link from the QR text>"`; type a wrong code three times, then repeat and type the right one | wrong: "stopped: nothing was paired" and the window closes; right: the desktop appears under Your devices as `PEER`, and the desktop lists this phone | open |
| DV-UT-S3-04 | Cellular and other networks cannot be trusted | Turn Wi-Fi off, cellular on; Devices screen | the cellular interface shows "not trusted" with its button disabled; **Show code** stays disabled | open |
| DV-UT-S3-05 | Borrow from the desktop | Tick **Borrow** for it (and grant `infer,state` on the desktop), then Try, **Use my devices** | the answer streams, marked `PEER` with the triangle and "served by peer:<name> (self-reported)"; the Ledger screen shows a "borrowed from peer" line | open |
| DV-UT-S3-06 | Focus: no dial while the app is not in front | Start a long answer, switch to another app, `ss -tnp \| grep java` over SSH; on the desktop `asom ledger export` | the connection is closed, no new connection opens while asom is behind, the answer is cut with the "app was paused" text, one outcome row exists | open |
| DV-UT-S3-07 | The identity key is protected only by the file system | `stat ~/.local/share/xyz.mdhv.asom.ut/identity/nik.p8`; check whether fscrypt is on for the home directory | mode 0600, readable by the user; the Devices screen says the key is protected only by disk encryption (fscrypt) if on | open |
| DV-UT-S3-08 | The QR draws on the real toolkit | **Show code** on the device; scan it with the desktop's camera app or a phone | the QR is a sharp square the other device can read (the app paints it from a PNG with a Canvas: ERR-UT3-6) | open |
