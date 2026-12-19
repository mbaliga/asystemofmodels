# apple/App notes (step 1)

Status: LAB, UNSIGNED, UNVERIFIED. Written in a container with no Swift, no Xcode, no GitHub access. No Swift file
here has ever been compiled, and no XCTest or XCUITest has ever run. Treat every statement of the form "this
should compile" as a hypothesis for the first hosted run (`.github/workflows/apple-app.yml`) to confirm or refute.

## What ran in the authoring container

- `python3 -I apple/App/ci/check_apple_hyle.py --selftest` and the real run: pass (vendor hashes match, no colour
  literal, no red/green token, violet/cyan only in `ProvenanceBadge.swift`, no networking API).
- `pick_sim.py --selftest`, `evidence.py --selftest`: pass.
- YAML parse of `project.yml` and `apple-app.yml`; `bash -n` on `install_xcodegen.sh`. No actionlint here.

## What never ran

XcodeGen, every `xcodebuild`, every simulator, every Swift compile, the install script (it needs github.com).

## Decisions and open items

- **Swift language mode.** App targets use `SWIFT_VERSION 6.0`. The vendored `HyleTokens.swift` has not been
  compiled under strict concurrency by anyone here. If CI fails on it, set `SWIFT_VERSION: "5.0"` for the failing
  target(s) in `project.yml` and paste the exact compiler error below, never edit the Hyle file.
  Compiler error record: none yet (no compile has happened).
- The three test targets are set to Swift 5 language mode as a precaution (XCTest/XCUIApplication isolation under
  Swift 6 could not be checked). This is not a Hyle-driven fallback.
- **XcodeGen pin.** `ci/xcodegen.lock` pins 2.48.0 with the real zip sha256 (`620c9f0d...ff892`), computed 2026-12-08
  from two downloads. 2.49.0 was rejected as only 13 days old. Publish dates came from the asset's HTTP
  Last-Modified header, not the GitHub release page (API was HTTP 403 here); `install_xcodegen.sh` re-verifies the hash in CI.
- **Action pins** (`actions/checkout` v4.3.1, `actions/upload-artifact` v4.6.2) were copied from `apple-ios.yml`, not
  re-resolved.
- **Fonts on watchOS.** Registered through `UIAppFonts` and, as a fallback, `CTFontManagerRegisterFontsForURL` at
  launch. Whether watchOS honours `UIAppFonts` is unverified. The About screen prints "font not loaded" per weight
  rather than falling back silently. `CTFontManager*` availability on watchOS is from memory; if it does not
  compile, drop the fallback and keep the About line.
- **Watch app.** Watch-only (`WKApplication`, `WKWatchOnly`; the installer refuses `WKRunsIndependentlyOfCompanionApp` alongside it), not embedded in the iPhone app.
  Hosted unit tests on a watchOS simulator (`TEST_HOST` for a watch app) are unproven.
- **XCUITest navigation** is best-effort (tab bar, sidebar row, More list) and may need adjusting after the first run.
  On iPhone the tab bar shows Status, Models, Devices, Bench and More (Ledger, About), so that no system overflow
  list appears.
- The guard checks Shared/, iOS/ and Watch/ for the colour rules; Tests/ legitimately name red/green tokens to
  assert they are unused.
- Hyle's OFL placeholder (`fonts/HyleDeco/OFL.txt`) is not vendored (OD-6). `LICENSE-NOTE.txt` is shown verbatim in About.
- No Keys screen (OD-7). No networking API anywhere; the guard enforces it.
- Device rows (iPhone, iPad, Apple Watch) stay NEEDS-DEVICE-VALIDATION pending an Apple Team ID (OD-2).

## S2 additions (package s2-apple-app) — UNVERIFIED, CI not yet run

See `docs/s2/APPLE.md` for the full account. Short form:

- The app now links the local packages `apple/AsomModels` and `apple/AsomEngine`. With no `AsomEngine/Artifacts` (the unedited
  S1 workflow) the engine resolves as a stub and the app shows "No local engine in this build".
- Networking is allowed in exactly one place: `apple/AsomModels/Sources/AsomModels/Download/`, through the ledgered
  `URLSessionDataDelegate` (guard rule R5/R5a/R5b/R5c). Everything under `apple/App` stays network-free. R6 keeps
  `Resources/catalogue.starter.v1.json` identical to `fixtures/catalogue.starter.v1.json`.
- The app and test targets are now `SWIFT_VERSION 5.0` (was 6.0 for the app targets): new engine/downloader code could not be
  compiled where it was written. Revisit after the first green hosted run.
- `ScreenTourUITests` markers changed with the screens; `OneClickE2EUITests` runs only with `TEST_RUNNER_ASOM_E2E=1`.
- DEBUG-only launch flags: `-asomAllowCiOnly YES` (offer the CI-only stories models), `-asomTamperModel <id>` (flip the pinned
  sha in memory to prove refusal), `-asomAutoRun <id>` (watch simulator E2E; prints `ASOM_E2E_RESULT` to stderr).
