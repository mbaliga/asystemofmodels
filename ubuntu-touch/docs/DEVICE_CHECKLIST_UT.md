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
