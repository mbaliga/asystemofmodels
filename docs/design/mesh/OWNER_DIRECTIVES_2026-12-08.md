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
