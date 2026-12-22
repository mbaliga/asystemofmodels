# Device checklist - Step S2 (one-click catalogue + on-device engine)

Every item starts as `NEEDS-DEVICE-VALIDATION`. A human on a real device fills the fields and
changes `status` to `VERIFIED` (or `FAILED`). `tools/evidence/matrix.py` reads this file the same way it
reads `docs/DEVICE_CHECKLIST_S1.md`: a platform counts as device-verified only with at least one entry
whose status is not `NEEDS-DEVICE-VALIDATION` and whose `device model`, `OS build` and `app build sha`
are filled. Never paste fabricated output; `evidence` is pasted command output or a screenshot path.
CI runs (emulators, simulators, hosted VMs) never close a row here (AD-10).

## DV-S2 index (what every platform section below repeats)

| Id | Check |
|---|---|
| DV-S2.1 | One-click of the class starter: one tap on the starter shows the consent sheet (bytes, licence, every host incl. the CDN redirect host, checksum source), downloads, verifies and shows "Verified on this device". |
| DV-S2.2 | A ledger row exists BEFORE the transfer: the first `egress: download` row (host `huggingface.co`, then the CDN host) is visible in the Ledger tab before the progress bar moves; one row per HTTP hop. |
| DV-S2.3 | A tampered file is refused: replace/flip a byte of the import or force a hash mismatch; the app shows the refusal and keeps no `weights.gguf`. |
| DV-S2.4 | Airplane mode still answers, with tok/s shown (inference with no network). |
| DV-S2.5 | The governor is visible (thermal / RAM guard state shown while generating). |
| DV-S2.6 | Owner (or the `catalogue-live` hash-large dispatch run) hashes the 4 starters larger than 1 GiB (qwen3-1.7b, qwen3-4b, qwen3-8b, qwen3-14b) and the result equals the pin in `fixtures/catalogue.starter.v1.json`. Until then the consent sheet shows "checksum: HF-reported" and the rows that depend on them cannot close. |

## Per-ABI evidence table (what CI can and cannot prove)

| Target | CI evidence | Device row |
|---|---|---|
| Android arm64-v8a (phone/tablet) | E1 only (built, never executed; the ARM `GGML_BACKEND_DL` CPU variants never load in CI) | NDV |
| Android armeabi-v7a | E1 only | NDV |
| Android x86_64 (emulator) | E3 EMULATOR EVIDENCE (x86 DL variants only) | n/a |
| Wear OS arm64-v8a | E1 only | NDV |
| Wear OS armeabi-v7a | E1 only | NDV |
| Wear OS x86_64 (emulator) | E3 EMULATOR EVIDENCE | n/a |
| iOS device arm64 (incl. Metal path) | E1 only | NDV |
| iOS / iPadOS simulator arm64 | E3 SIMULATOR (CPU, `n_gpu_layers=0`) | n/a |
| watchOS device arm64 | E1 only | NDV |
| watchOS device arm64_32 | E1 only (runtime provable on a device only) | NDV |
| watchOS simulator arm64 | E3 SIMULATOR, only if spike S2-W1 passes | n/a |
| macOS arm64 / x86_64, Windows x64 / arm64, Linux x86_64 / aarch64 | E4 VIRTUALIZED on hosted runners (not device evidence) | NDV |
| Ubuntu Touch aarch64 node jar | E4 VIRTUALIZED on `ubuntu-24.04-arm` (not Lomiri, not click confinement) | NDV |

## android-phone

Android phone. Class starter: `qwen3-1.7b`.

### DV-S2-android-phone.01 One-click of the class starter

Tap the class starter (`qwen3-1.7b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-phone.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-phone.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-phone.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-phone.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-phone.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## android-tablet

Android tablet. Class starter: `qwen3-1.7b`.

### DV-S2-android-tablet.01 One-click of the class starter

Tap the class starter (`qwen3-1.7b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-tablet.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-tablet.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-tablet.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-tablet.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-android-tablet.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## wear-os

Wear OS. Class starter: `smollm2-360m-instruct-q8`.

### DV-S2-wear-os.01 One-click of the class starter

Tap the class starter (`smollm2-360m-instruct-q8`; checksum source today: hashed). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-wear-os.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-wear-os.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-wear-os.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-wear-os.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-wear-os.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB. (Not required for this starter: it is hashed by us in CI; confirm the CI hash only.)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## ios

iPhone (iOS). Class starter: `qwen3-1.7b`.

### DV-S2-ios.01 One-click of the class starter

Tap the class starter (`qwen3-1.7b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ios.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ios.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ios.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ios.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ios.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## ipados

iPad (iPadOS). Class starter: `qwen3-1.7b`.

### DV-S2-ipados.01 One-click of the class starter

Tap the class starter (`qwen3-1.7b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ipados.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ipados.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ipados.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ipados.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ipados.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## watchos

Apple Watch (watchOS). Class starter: `smollm2-135m-instruct-q4km`.

### DV-S2-watchos.01 One-click of the class starter

Tap the class starter (`smollm2-135m-instruct-q4km`; checksum source today: hashed). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-watchos.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-watchos.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-watchos.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-watchos.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-watchos.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB. (Not required for this starter: it is hashed by us in CI; confirm the CI hash only.)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## macos-arm64

Mac arm64 (Apple silicon, laptop class). Class starter: `qwen3-8b`.

### DV-S2-macos-arm64.01 One-click of the class starter

Tap the class starter (`qwen3-8b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-arm64.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-arm64.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-arm64.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-arm64.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-arm64.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## macos-x86_64

Mac Intel x86_64 (laptop class). Class starter: `qwen3-1.7b`.

### DV-S2-macos-x86_64.01 One-click of the class starter

Tap the class starter (`qwen3-1.7b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-x86_64.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-x86_64.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-x86_64.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-x86_64.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-macos-x86_64.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## windows-x64

Windows x64 (laptop class; desktop class starter is qwen3-8b). Class starter: `qwen3-4b`.

### DV-S2-windows-x64.01 One-click of the class starter

Tap the class starter (`qwen3-4b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-x64.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-x64.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-x64.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-x64.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-x64.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## windows-arm64

Windows arm64 (laptop class). Class starter: `qwen3-4b`.

### DV-S2-windows-arm64.01 One-click of the class starter

Tap the class starter (`qwen3-4b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-arm64.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-arm64.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-arm64.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-arm64.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-windows-arm64.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## linux-x86_64

Linux x86_64 (desktop class). Class starter: `qwen3-8b`.

### DV-S2-linux-x86_64.01 One-click of the class starter

Tap the class starter (`qwen3-8b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-x86_64.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-x86_64.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-x86_64.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-x86_64.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-x86_64.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## linux-aarch64

Linux aarch64 (desktop class). Class starter: `qwen3-8b`.

### DV-S2-linux-aarch64.01 One-click of the class starter

Tap the class starter (`qwen3-8b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-aarch64.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-aarch64.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-aarch64.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-aarch64.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-linux-aarch64.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## steam-deck-x86_64

Steam Deck x86_64 (handheld class via DMI). Class starter: `qwen3-4b`.

### DV-S2-steam-deck-x86_64.01 One-click of the class starter

Tap the class starter (`qwen3-4b`; checksum source today: hf-reported). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-steam-deck-x86_64.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-steam-deck-x86_64.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-steam-deck-x86_64.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-steam-deck-x86_64.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-steam-deck-x86_64.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

## ubuntu-touch

Ubuntu Touch (phone class, ut-host aarch64). Class starter: `qwen3-0.6b`.

### DV-S2-ubuntu-touch.01 One-click of the class starter

Tap the class starter (`qwen3-0.6b`; checksum source today: hashed). Consent sheet, download, verify, load, conformance smoke, "Verified on this device" with evidence level, engine commit, backend, tok/s.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ubuntu-touch.02 Ledger row before transfer

Open the Ledger tab while the download starts: the `egress: download` rows (one per HTTP hop) appear before any progress.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ubuntu-touch.03 Tampered file refused

Import or download a file with one flipped byte: refused with HashMismatch, no `weights.gguf` left.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ubuntu-touch.04 Airplane mode answers with tok/s

Enable airplane mode, ask the loaded model a question: it answers and shows tok/s; the Ledger shows an `egress: local` row and no network row.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ubuntu-touch.05 Governor visible

While generating, the thermal / RAM governor state is visible on screen.

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

### DV-S2-ubuntu-touch.06 Owner hash of the >1 GiB starters

Hash the downloaded starter with sha256 on a computer (or point to the `catalogue-live` hash-large run URL) and compare with the pin. Applies when the class starter is larger than 1 GiB. (Not required for this starter: it is hashed by us in CI; confirm the CI hash only.)

- status: NEEDS-DEVICE-VALIDATION
- device model:
- OS build:
- app build sha:
- evidence:
- date:

