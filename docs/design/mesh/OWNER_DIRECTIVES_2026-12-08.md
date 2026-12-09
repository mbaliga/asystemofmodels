# Owner directive, 2026-12-08: every platform, the catalogue, the mesh and the benchmark app

Recorded by the session on the owner's instruction; binding on later sessions. Summary in
`ASOM_ROADMAP_BRIEF.md` §14 items 9 and 10.

## Verbatim

> 1. Complete the Hyle-based app for every platform including iOS and iPadOS. That means watches as well if and
>    when we have models we can run on watches (which I know we do)
> 2. catalogue of one-click models has to exist and be verified working on every device.
> 3. Make pairing a reality. An ASOM mesh needs to be created that includes cloud models so that they all work in
>    tandem, there is a load balancing feature that delegates tasks to different devices, and pairing with the ASOM
>    benchmark app to know the device's capabilities.
> 4. ASOM benchmark app that lets you run real AI tasks/tests on each device so that it can feed up to the ASOM mesh
>    to provide true-to-life results.
>
> DO all these in order. Make sure everything is complete.

## Readings taken (acting decisions, submitted for ratification)

- **AD-8 (gates).** See roadmap §14 item 10.
- **AD-9 (platform list).** "Every platform" = Android, Wear OS, iOS, iPadOS, watchOS, macOS on Apple silicon and
  Intel, Windows, Linux, Ubuntu Touch. Watches are included because small models (under ~1B parameters, quantised)
  run on current watch hardware; watch apps are companions that can also run a watch-size model locally.
- **AD-10 (verification).** "Verified working on every device" is reported per device class with the evidence
  level actually reached: unit/CI, emulator or simulator, real device. Only a real-device run closes a device item.

## Addendum 2026-12-09 (owner)

> I want to download asom across my devices, and test the creation and load testing of the network. Apple Silicon
> mac, Windows Surface Laptop 11, multiple Android phones, Headless Debian, and 2 Arch running KDEs are the test mix
> I have.
>
> The benchmarking app is a separate app or a feature that benchmarks the phone and sends data back to the network.
> The requester device, if it has a model on it can decide who to go to and who to kick off- or in its absence this
> can be done by the loop.

Readings taken (acting decisions, submitted for ratification):

- **AD-11 (device mix; answers OD-3).** The owner's validation fleet: one macOS Apple-silicon machine, one Windows
  Surface Laptop (arch to be read on the device: the Windows x64 and arm64 builds both ship), several Android
  phones, one headless Debian host (node and CLI only, no UI: the `.deb` and tarball lanes), two Arch Linux KDE
  desktops (the Linux desktop UI plus node). iPhone, iPad, Apple Watch, Wear OS, Intel Mac and Ubuntu Touch stay
  built and CI-tested; their device rows stay NEEDS-DEVICE-VALIDATION with no device to close them.
- **AD-12 (delivery for testing).** Builds reach the owner's devices as the UNSIGNED CI artifacts of each workflow
  run (downloaded while signed in to GitHub), plus a per-OS install note. Nothing is signed or published as a
  release. Each OS's first-run warning for unsigned software (Gatekeeper, SmartScreen, Android "unknown sources") is
  expected and documented.
- **AD-13 (priority inside S2 and S3).** The order S1 → S2 → S3 → S4 stands. Inside S2 and S3, the owner's five
  device classes (Android, macOS arm64, Windows, Linux x86_64 headless and KDE) are built and made testable first;
  the other classes follow in the same step before it closes.
- **AD-14 (requester-side routing).** The requesting node routes. If it has a local model loaded, that model may
  advise the choice of lender and the eviction ("kick off") of a slow or failing lender, within the deterministic
  router's hard limits (pairing, consent, cloud policy, budgets, cooldowns), which it can never override; the
  advice and its outcome are recorded in the route record and ledger. Without a local model, the deterministic mesh
  router loop decides alone. The router's decision is always the one executed and logged.
- **AD-15 (benchmark form).** The benchmark is a feature of each asom app (a Bench screen, plus an Android launcher
  alias and a desktop CLI), not a separate install. Its signed results go to paired nodes and feed the router (S4).
- **AD-16 (load testing).** S3 ships a mesh load generator (desktop CLI) and a fleet test checklist for the owner's
  devices: pair all, run a sustained mixed load, kill and rejoin nodes, and read the per-node ledger and router
  decisions.
