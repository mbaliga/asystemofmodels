# Installing the UNSIGNED S3 builds on the owner's fleet (s3-fleet)

Every build in S3 reaches your devices as an **UNSIGNED CI artifact** of a workflow run (AD-12). Nothing is signed, notarised, published to a store or released; the artifact names say
`UNSIGNED-not-for-release` and the artifacts expire after **7 days**. Each operating system warns the first time you run unsigned software: that warning is expected, and this page says how to
get past it on purpose. Hosted CI runs are VIRTUALIZED and are not device evidence; your own devices are the checklist in [`docs/DEVICE_CHECKLIST_S3.md`](../DEVICE_CHECKLIST_S3.md).

The per-OS detail of the node (units, the Windows firewall rule, the macOS terminal commands, the Arch package) is in [`desktop/docs/INSTALL.md`](../../desktop/docs/INSTALL.md); this page is the
fetch-and-first-run layer on top of it and adds the load generator and the glibc question.

## Fetching the artifacts

1. Sign in to GitHub in a browser and open the repository's **Actions** tab. Pick the latest successful run of the workflow named below (the branch you were told to test).
2. Scroll to **Artifacts**, download the one for your device (a zip), and unzip it. A browser download of a workflow artifact needs you signed in; the files carry no credentials.
3. Verify what you can: `sha256sum -c SHA256SUMS` where the artifact has one (the Linux and macOS ones do). A checksum shipped next to the file is an integrity check, **not a signature**.

| Device | Workflow | Artifact name | What is inside |
|---|---|---|---|
| Headless Debian, Arch KDE | `desktop-mesh.yml` | `asom-linux-x86_64-UNSIGNED-not-for-release` | `.deb`, `.tar.gz`, `.rpm`, AppImage, `install.sh`, `SHA256SUMS` |
| Windows Surface | `desktop-mesh.yml` | `asom-windows-AMD64-UNSIGNED-not-for-release` or `asom-windows-ARM64-...` | the per-user `.msi` |
| macOS (Apple silicon) | `desktop-mesh.yml` | `asom-macos-arm64-macos-26-UNSIGNED-not-for-release` | `.dmg` and `.pkg` |
| Android phones | `android-mesh.yml` | `android-mesh-apks-UNSIGNED-not-for-release` | debug APKs |
| The load generator, every OS | `mesh-e2e.yml` | `asom-loadgen-<os>-<arch>-UNSIGNED-not-for-release` | `asom-loadgen/{bin,lib,runtime}` (a bundled Java runtime; nothing to install) |

## macOS (Apple silicon): Gatekeeper and the Local Network prompt

- Open the `.dmg`, drag **asom-node.app** to Applications (or `sudo installer -pkg <the .pkg> -target /`).
- The app is ad-hoc signed only, so Gatekeeper refuses a double-click. Either right-click the app, choose **Open**, then **Open** again in the dialog (once), or clear the quarantine mark yourself:
  `xattr -dr com.apple.quarantine /Applications/asom-node.app`. Apple's own message is "cannot be opened because the developer cannot be verified": that is this build, as designed.
- Run it from Terminal so the trust questions have a terminal to appear on: `/Applications/asom-node.app/Contents/MacOS/asom-node --mode=user --interactive`.
- The first time asom uses the network, macOS asks whether it may find and connect to devices on the local network (the **Local Network** prompt). Allow it; if you declined, enable it in
  System Settings > Privacy & Security > Local Network. asom does not use Bonjour, so no service is advertised.
- The macOS node has no control socket in S3, so `asom-loadgen run` cannot drive it (exit 69); use the console (`chat <model> "..."`) or the phones for load there.

## Windows (Surface Laptop): SmartScreen, the printed rule, x64 or arm64

1. **Read the architecture first:** Settings > System > About > "System type". `x64-based PC` takes the `AMD64` MSI; `ARM-based PC` takes the `ARM64` MSI. (Both ship; the wrong one fails to start or runs slowly under emulation.)
2. Run the `.msi`. **SmartScreen** says "Windows protected your PC" because the file is unsigned: choose **More info**, then **Run anyway**. The install is per user, into `%LOCALAPPDATA%\asom-node`.
3. Start the node in Windows Terminal: `"%LOCALAPPDATA%\asom-node\asom-node.exe" --mode=user --interactive`. Trust questions (enable, pair, lend, keys) are asked THERE; Windows has no control socket yet.
4. The listener stays closed until a firewall rule exists with exactly the right scopes. asom never applies it. Print it, read it, then run it once in an **administrator** terminal:
   `"%LOCALAPPDATA%\asom-node\asom.exe" mesh firewall --type lan` (Ethernet) or `--type wireless` (Wi-Fi) prints
   `netsh advfirewall firewall add rule name="asom mesh <port>" dir=in action=allow protocol=TCP localport=<port> remoteip=localsubnet profile=private interfacetype=<lan|wireless>`.
   Also set the network's category to **Private** (Settings > Network & internet > the network > Network profile type). Public or unknown keeps the listener closed.

## Android: unknown apps

- Download the APKs artifact on the phone (or copy it over) and open the `.apk`. Android asks to allow your browser or file manager to **install unknown apps**: allow it for that one app,
  install, then turn the permission off again (Settings > Apps > Special access > Install unknown apps).
- Play Protect may say the app is unrecognised: that is expected for a debug build. Choose **Install anyway**.
- The phone needs to be on the same network as the other devices, with the network confirmed in the app (one tap again after every Wi-Fi reconnect: the Android fingerprint is weak).

## Debian: `sudo apt install ./asom-desktop_*.deb`, and the glibc check

```
cat /etc/debian_version; ldd --version | head -1          # note both (OD-S3-11)
sudo apt install ./asom-desktop_<ver>_amd64.deb           # NOT `dpkg -i`: apt resolves the dependencies and says what is missing
asom --version
```

The Java part of the node runs on the bundled runtime on any recent Debian. **The native llama.cpp engine is built on Ubuntu 24.04 (glibc 2.39)**: Debian 13 (glibc 2.41) is tested in CI
(`mesh-e2e.yml` node A), Debian 12 (glibc 2.36) is only **probed** (job `debian12-probe` records whether `apt install` works and, separately, whether the library loads). If your Debian is 12 or older
and the engine does not load, the node still starts, lends nothing from llama.cpp and says `No local engine in this build`; tell the checklist (row S3.21) the Debian version and the `ldd` line. Do not work around it
by copying libraries around.

Then, on the headless box (no UI), over ssh with a terminal (`-t`), the CLI as in `desktop/docs/INSTALL.md`: `asom --mode=system mesh enable`, `lan confirm`, `pair show` (it prints a terminal QR and a link).

## Arch Linux with KDE: the tarball and a KDE launcher

```
tar -xzf asom-desktop-<ver>-linux-x86_64.tar.gz -C ~/.local/opt && ln -sfn ~/.local/opt/asom-desktop-<ver>-linux-x86_64 ~/.local/opt/asom-current
~/.local/opt/asom-current/bin/asom-node --mode=user &          # or install the user unit as desktop/docs/INSTALL.md describes
~/.local/opt/asom-current/bin/asom mesh enable
```

A KDE launcher is a `.desktop` file (the Compose app is the one with a window):

```
# ~/.local/share/applications/asom.desktop
[Desktop Entry]
Type=Application
Name=asom
Exec=%h/.local/opt/asom-current/bin/asom-node --mode=user
Terminal=true
Categories=Utility;
```

(`Terminal=true` because a trust question has to be answered somewhere; the `asom` CLI in a terminal is the supported way.) The Arch package (`makepkg`) route is in `desktop/docs/INSTALL.md`.

## Linux: the nft rule from `asom doctor`

On every Linux box the mesh port is reachable from any network the machine is on until you add a rule: asom confirms ONE network but a plain listener cannot refuse another interface by itself.
`asom doctor` prints the nftables rule that drops TCP to the mesh port except on the confirmed interface and checks for it read-only; it NEVER applies it:

```
asom doctor                          # says `weak-host exposure: rule absent`, prints the rule
asom doctor --rule-only | sudo nft -f -     # you apply it, after reading it (system unit: asom --mode=system doctor --rule-only | sudo nft -f -)
asom doctor                          # now `rule present`
```

The rule does not survive a reboot unless you add it to your nftables configuration yourself (`/etc/nftables.conf`); asom does not edit that file.

## The load generator

`asom-loadgen` is a test tool for your own fleet. It sends requests to its OWN node only (over that node's control socket) and writes what happened to a directory you name; it opens no network connection
and reads no other node's ledger. Unzip the artifact for your OS; run `asom-loadgen/bin/asom-loadgen --help`. It needs the node to be running with the mesh enabled. On Windows and macOS it exits 69 ("no control
transport") because those nodes serve no control socket in S3; its `report` and `replay` commands still work there on exported files. See [`docs/s3/FLEET.md`](FLEET.md) for what it measures.
