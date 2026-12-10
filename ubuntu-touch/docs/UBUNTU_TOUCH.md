# asom on Ubuntu Touch: what runs when, what leaves the phone, what the limits are

Status: UT-0 scaffold. Nothing here is released, and nothing described as "the app does X" has been seen on a phone yet: device
behaviour is listed in `DEVICE_CHECKLIST_UT.md` as NEEDS-DEVICE-VALIDATION.

## What runs when

- **Only while asom is open on screen.** Lomiri freezes an app that is not in front, together with everything the app started, and
  the system suspends about four seconds after the display goes off. asom neither works around this nor asks you to change any
  system setting. It does not run at boot, has no background service, and never shows a notification.
- **Two processes, one pipe.** The screen you see (QML) starts a small Java program that is bundled in the app. They talk over an
  anonymous pipe that no other program can open. There is **no network port, no local server, no address** to connect to: other
  apps on the phone cannot use asom, on purpose.
- **Before it starts the Java program, the app checks two checksum lists** (the bundled Java runtime and the program) against the
  files in its own install directory. If a file was changed, it does not start and the Status screen says which part. If the click
  carries the local-model engine (S2), a third list (the engine libraries) is checked the same way; a changed library means the
  program starts **without** the engine and the Status screen says so.
- **When you leave the app or lock the phone,** the program stops what it is doing, closes anything it opened and writes down
  what was cut off. It never repeats a request by itself: your text has already left, and repeating it would send it a second time.

## What leaves the phone

Nothing, by itself. asom sends nothing when it starts, sits open, or is idle: it does not check for updates, count starts, report
crashes, or use the push service. Text leaves only when **you** press Send, and then only to a device **you** paired, never to a
cloud service (there are no cloud keys on Ubuntu Touch). Every network event is written to the ledger on this phone, which you can read on
the Ledger screen. Without a paired device (S3) nothing can leave at all.

**S2 (models).** The one thing that can leave the phone besides your own text is a model download, and only after you tap Download on
the Models screen and accept its consent screen (size, licence, the sites it will contact, the checksum, free storage). It contacts only
`huggingface.co` and the content network it redirects to (`*.hf.co`); every request is written to your ledger before the answer is read,
and if the ledger cannot be written the download is refused. The file is checked against its checksum and deleted if it does not match.
It runs only while the app is open, and Cancel keeps what has arrived so you can resume. The model then answers **on this phone**, in
the same Java program that is bundled in the app: still no network port and no server, and it works in airplane mode. An answer from it
is marked "LOCAL" and "this device" and adds one `local` row to the ledger. Details and limits: `docs/s2/UBUNTU_TOUCH.md`.

**S3 (your own devices).** The Devices screen pairs this phone with a computer or phone of yours, and Try then has **Use my devices**. Nothing happens until you do it:
you first say which network you trust (only Wi-Fi or Ethernet; never cellular), then tap **Show code**. That opens a **two-minute** window in which this phone listens on that network
and nowhere else, and shows a QR code; the other device scans it, shows a short code on its own screen, and you **type** that code here. A wrong code pairs nothing. When the window ends,
or the pairing does, the phone stops listening. After that this phone only ever **asks** a paired device you ticked **Borrow** for, and only while asom is in front: your prompt leaves the
phone inside that request, to that device, and every request is a row in the ledger. It holds no keys and lends nothing. Its identity key is a file in this app's private folder, protected
only by your phone's disk encryption (fscrypt) if you turned it on. Details and limits: `docs/s3/UBUNTU_TOUCH.md`.

What is **not** asom's: the OpenStore checks for updates on its own, with your device model and OS version; UBports system updates;
any VPN you installed yourself. asom never installs, configures or depends on a VPN. Without one, this phone reaches only devices
on the same Wi-Fi.

## The node key, and its limits

The node's identity will be a key file in the app's private folder (UT-1). Be clear about what that protects:

- It is readable by anything that runs as you outside the app's confinement: the Terminal app, `adb shell`, SSH, an unconfined app,
  a Libertine container, and root.
- It does not prove the key exists on this phone only. Copying the app's data folder (MTP, adb, a backup tool) to another device
  copies the node's identity. The right move is to pair again, not to restore.
- It is encrypted at rest only if you turned on filesystem encryption where your device supports it (experimental on 24.04).
  Without it, a stolen powered-off phone gives its key to anyone who can read the flash.
- There is no lock-screen binding for the key. What asom does instead is behaviour: it does not start new requests unless the app
  is in front and has said so within the last ten seconds. A stolen phone that is unlocked and running keeps its pairings until
  you revoke them on your other devices.
- Peers see this device as "key storage: file (self-reported)". A pin proves "the key you paired", never "this phone's hardware".

## Names

Device names and models shown by asom are **what a peer says about itself** and are labelled "(self-reported)". A peer's name can
be anything, including characters that look like something else, so control and formatting characters in it are replaced before
they are shown.

## Colour

Colour is never the only signal. The pair violet (this device) and cyan (a peer) always comes with a shape (diamond, triangle) and
a word. Red and green are not used to mean anything.

## Verification status

This document describes intended behaviour. The pieces that were checked in a lab (framing, the lifecycle rules, error words, the
provenance line, the Java runtime, the checksum loader) are listed in `../README.md`; nothing was checked on a phone.
