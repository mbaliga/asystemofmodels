# Install and run the asom node on the owner's devices (s3-desktop, stage C)

Every artifact below is **UNSIGNED, not for release**, built by `.github/workflows/desktop-mesh.yml` (retention 7 days) or by the scripts named here. Hosted CI results are
VIRTUALIZED and are not device evidence; every step on the owner's own machines is `NEEDS-DEVICE-VALIDATION` until you paste real output (the fleet checklist is separate).

What every OS has in common:

- The node starts with **no listener**. The mesh listener (TCP, on the one network you confirm) opens only while the node is lending, a pairing window is open, or a borrow is running.
- A **trust-raising verb** (`mesh enable`, `lan confirm`, `pair show`, `pair join`, `peers grant`, `lend on`, `keys add`, `unlock`, `manifest share`, `advisor on`, `restore`) is asked on a
  terminal of the NODE'S OWN. Linux uses the tty handoff over the control socket. **Windows and macOS use `asom-node --interactive`**: the node itself reads the answer from its own
  console (D-S3-14). Nothing secret is ever a socket frame, a log line or a ledger row.
- `--interactive` needs a REAL terminal. Run from a pipe, a service or a script it exits 78 and says so.
- Hosted wording: the test network in CI is the loopback adapter; a real pairing across two of your devices is the owner's checklist.

## Headless Debian (the `.deb`; node and CLI only)

```
sudo apt install ./asom-desktop_<ver>_<arch>.deb          # installs /opt/asom, /usr/bin/asom, the units (disabled), the `asom` service user
sudo systemctl enable --now asom                            # the SYSTEM unit, User=asom, no output to the journal; lending stays OFF
ssh -t <host> asom --mode=system mesh enable                              # -t: a trust verb needs a terminal. Answer y.
ssh -t <host> asom --mode=system lan confirm                              # lists networks (ifindex:N); then:
ssh -t <host> asom --mode=system lan confirm ifindex:<N>
ssh -t <host> asom --mode=system pair show                                # prints the link and a QR; type the code shown on the other device when asked
asom --mode=system doctor                                   # prints the nftables rule for the weak-host model and checks for it read-only
```

Every `asom` command on a system-unit node needs `--mode=system` (the CLI defaults to the foreground node's socket under `$XDG_RUNTIME_DIR`; the system unit's is `/run/asom/ctl.sock`). On a dedicated-user node (system unit) your login user must be in group `asom` to reach the control socket. The service user cannot be logged into. `asom doctor` NEVER applies the rule;
apply it yourself: `asom --mode=system doctor --rule-only | sudo nft -f -` (`--rule-only` prints nothing but the rule on stdout, so the pipe is the same one `c18-netns.py` runs), then `asom --mode=system doctor` says `rule present`.
Remove: `sudo apt remove asom-desktop` (state in `/var/lib/asom` stays; `purge` does not delete your identity either, by design: delete it yourself if you mean to).

## Arch Linux with KDE (two machines)

Either the Arch package or the AppImage. Both hold the same jlink runtime; neither needs a JDK.

```
# Arch package (makepkg refuses root: run as your user)
bash desktop/packaging/linux/build-arch-pkg.sh --tarball asom-desktop-<ver>-linux-x86_64.tar.gz --out .
sudo pacman -U asom-desktop-<ver>-1-x86_64.pkg.tar.zst
systemctl --user enable --now asom                          # the USER unit: runs as you, so the node reports `shared-uid` (T17(b))

# or the AppImage (needs FUSE 2, or run it with --appimage-extract-and-run)
chmod +x asom-<ver>-x86_64-UNSIGNED-not-for-release.AppImage
./asom-<ver>-x86_64-UNSIGNED-not-for-release.AppImage --mode=user &
./asom-<ver>-x86_64-UNSIGNED-not-for-release.AppImage cli mesh enable
```

The Compose app (Devices and Keys screens) is started from the desktop build (`./gradlew -p desktop :app-ui:run`); a KDE session is enough. The doctor rule is the same as on Debian, with `--mode=user` instead of `--mode=system`: `asom --mode=user doctor --rule-only | sudo nft -f -`.

## macOS on Apple silicon (the dmg or the pkg)

```
open asom-desktop-<ver>-macos-arm64-UNSIGNED-not-for-release.dmg       # drag asom-node.app to Applications, or: sudo installer -pkg <the .pkg> -target /
xattr -dr com.apple.quarantine /Applications/asom-node.app             # an UNSIGNED app: or right-click, Open, once
/Applications/asom-node.app/Contents/MacOS/asom-node --mode=user --interactive
```

In the `asom>` prompt: `mesh enable`, `lan confirm`, `lan confirm <id>`, `pair show` or `pair join "<link>"`, `peers`, `peers grant <tag> --scopes infer,state`, `lend on`, `chat <model> "<prompt>"`, `exit`.
macOS asks once whether asom may use the local network (`NSLocalNetworkUsageDescription`; there is no Bonjour, no `NSBonjourServices`).

**Stated limits.** D-S3-13: the S-M3 hardened launcher is not built, so the node is rated "same-user compromise = node compromise" (a process of your own user can start it with `JAVA_TOOL_OPTIONS`).
The macOS tty handoff and control socket are not built, so only `--interactive` runs trust verbs. Keys: the passphrase-wrapped file vault (the Keychain ThisDeviceOnly vault is not built). The key tier is the
Secure Enclave where the device has one, the file tier otherwise.

## Windows (Surface Laptop; read the architecture first)

```
echo %PROCESSOR_ARCHITECTURE%                                              # ARM64: use the windows-ARM64 MSI; AMD64: the windows-AMD64 MSI
msiexec /i asom-desktop-<ver>-windows-<arch>-UNSIGNED-not-for-release.msi  # per user, into %LOCALAPPDATA%\asom-node. SmartScreen warns: it is unsigned.
"%LOCALAPPDATA%\asom-node\asom-node.exe" --mode=user --interactive         # in Windows Terminal; keys and trust verbs are entered HERE only
"%LOCALAPPDATA%\asom-node\asom.exe" mesh firewall --type lan               # PRINTS the netsh rule for Ethernet (use --type wireless for Wi-Fi); asom never applies it
```

Run the printed `netsh advfirewall firewall add rule ... profile=private interfacetype=lan` once in an ADMINISTRATOR terminal, and make sure the network category is **Private**
(Settings, Network). The listener stays closed on a Public or unknown network and without a rule with exactly those scopes. Trust-raising verbs over the control socket are refused on Windows
("use the desktop app"): the control socket is not bound there yet; `--interactive` and the Compose app host the mesh in-process.
Keys: DPAPI, user scope, entered only in-process. Remove: `msiexec /x <the msi>` (your state in `%LOCALAPPDATA%\asom` stays).
