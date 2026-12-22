# Privacy Policy — asom

> **This is the working copy, not the hosted one.** The URL Play Console points at
> is **https://asystemofcells.com/asom/privacy**. Keep the two in sync by hand.

**Last updated: 22 December 2026**

asom is a model-routing app for Android (package `xyz.mdhv.asom`), made by
A System of Cells. Its whole purpose is making network egress visible, so this
policy is unusually specific about it.

## The short version

asom has no accounts, no advertising, no analytics and no tracking. We operate no
servers and receive nothing. The only requests the app makes are the ones you, or an
app you approved, asked for: to the AI provider you chose with your own key, to download
a model you picked, or to another device of yours that you paired. **Every one of them is
written to a ledger you can read**.

## What the app collects

**Nothing reaches us.** There is no telemetry, no crash reporting and no analytics
SDK in the build. This is a build-failing rule of the project, not a setting.

## What is sent off your device, and to whom

Exactly three kinds of request, and no others:

1. **Requests to an AI provider.** When you or an app you approved asks for a cloud
   model, asom sends the request, with the text in it, to the provider you added a key
   for (OpenRouter, Groq or Anthropic), using **your** key, over HTTPS. That provider
   handles it under its own privacy policy. We are not in the middle.
2. **Model downloads**, when you ask for one. The file comes from Hugging Face
   (huggingface.co and its download servers). The app shows the size, licence and source
   first. Hugging Face sees your IP address, as with any download.
3. **Your own other devices**, only if you turn on "Use my devices", which is off until
   you do. Requests from the apps you allow can then go to a device you paired on both
   sides, over an encrypted connection on a network you confirmed. Paired devices can also
   see coarse status, such as whether this phone is busy or charging, if you allow it for
   that device.

A model you downloaded answers on your phone, and then nothing is sent anywhere.

The list of providers and models is part of the app. The app fetches no list and does
not check for anything in the background.

**Every one of those requests writes a ledger row.** The row the dashboard shows and the
record the API reports are built from the same object, so they cannot disagree.

## The server is local only

The server that answers your apps listens on your device's loopback address, `127.0.0.1`.
It is **never** bound to your network, so nothing on your Wi-Fi, and nothing on the
internet, can reach it. Only apps on your own device can connect.

An app is approved by you, by name, after Android itself has confirmed which app is
asking. It then uses a token made for it alone, which you can revoke at any time.

"Use my devices" is separate. While you lend this phone or pair a device, a second
listener accepts connections on the network you confirmed, from your paired devices only.
It is closed the rest of the time.

## Your API keys

Your keys are wrapped by the Android Keystore and stored encrypted on your device.
They are entered in one place, the Keys screen, and:

- they are never returned in any API response,
- they are never written to any log,
- they are never written to the ledger,
- they are sent only to the provider they belong to.

## What is stored, and where

Your keys, settings, approved apps, paired devices, model files and the egress ledger all
live in the app's private storage on your device. They are left out of cloud backups and
of phone-to-phone transfers. Uninstalling asom deletes all of it.

The ledger holds no prompts or answers. A debugging option, off until you turn it on,
keeps the text of requests and of some answers on the device for 24 hours, then deletes it.

The ledger is yours. If you export it, that is a share sheet you invoke, and the
app shows you the exact payload before anything is handed off.

## Permissions, and why each exists

| Permission | Why |
|---|---|
| `INTERNET` | Requests to your provider, model downloads, and the local server. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | Keep the local server running while apps are using it. |
| `POST_NOTIFICATIONS` | For the notification showing the server is running. |
| `RECEIVE_BOOT_COMPLETED` | To start the server after a reboot, if you asked it to, and to resume a download. |
| `ACCESS_NETWORK_STATE`, `WAKE_LOCK` | To download on Wi-Fi only, and to finish a download with the screen off. |
| `CAMERA` | Only to scan the pairing code of another device of yours. No picture is kept. Optional. |

## Children

asom is not directed at children and collects no personal information from anyone,
including children.

## Changes

If this policy changes, the "Last updated" date above changes with it, and the
revised policy is published at this same URL.

## Contact

asom is made by **A System of Cells**. Questions about this policy or the app:
asom@asystemofcells.com
