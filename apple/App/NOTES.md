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
- **XcodeGen pin is PENDING.** `ci/xcodegen.lock` has `sha256=PENDING`; github.com was unreachable (HTTP 403) so
  the "newest release at least 14 days old" rule and the zip hash could not be checked. `install_xcodegen.sh` fails
  closed and prints the computed hash; the first run of the `ios`, `watch` and `ios-device` jobs will therefore
  fail at that step until an owner/integrator confirms the version and commits the hash.
- **Action pins** (`actions/checkout` v4.3.1, `actions/upload-artifact` v4.6.2) were copied from `apple-ios.yml`, not
  re-resolved.
- **Fonts on watchOS.** Registered through `UIAppFonts` and, as a fallback, `CTFontManagerRegisterFontsForURL` at
  launch. Whether watchOS honours `UIAppFonts` is unverified. The About screen prints "font not loaded" per weight
  rather than falling back silently. `CTFontManager*` availability on watchOS is from memory; if it does not
  compile, drop the fallback and keep the About line.
- **Watch app.** Independent (`WKApplication`, `WKRunsIndependentlyOfCompanionApp`), not embedded in the iPhone app.
  Hosted unit tests on a watchOS simulator (`TEST_HOST` for a watch app) are unproven.
- **XCUITest navigation** is best-effort (tab bar, sidebar row, More list) and may need adjusting after the first run.
  On iPhone the tab bar shows Status, Models, Devices, Bench and More (Ledger, About), so that no system overflow
  list appears.
- The guard checks Shared/, iOS/ and Watch/ for the colour rules; Tests/ legitimately name red/green tokens to
  assert they are unused.
- Hyle's OFL placeholder (`fonts/HyleDeco/OFL.txt`) is not vendored (OD-6). `LICENSE-NOTE.txt` is shown verbatim in About.
- No Keys screen (OD-7). No networking API anywhere; the guard enforces it.
- Device rows (iPhone, iPad, Apple Watch) stay NEEDS-DEVICE-VALIDATION pending an Apple Team ID (OD-2).
