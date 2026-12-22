# asom — Play Console answer sheet

> Only the **deltas** from `Personal-Tracker/store/HOUSE_DEFAULTS.md`.

| | |
|---|---|
| applicationId | `xyz.mdhv.asom` |
| Version at time of writing | `0.1.0` (versionCode `1`) |
| Category | **Tools** |
| Tags | ai, llm, api, byok, router, privacy, developer tools |
| Target API | 36 (Play's floor for phone apps since 31 August 2026) |
| Contact email | `asom@asystemofcells.com` |
| Website | `https://asystemofcells.com/asom` |
| Privacy policy | `https://asystemofcells.com/asom/privacy` |

## Deltas from the house defaults

### What the uploaded build is
The bundle from `.github/workflows/signed-release.yml`: the release build **with** the llama.cpp engine
(`-Pasom.engine.native=true`; arm64-v8a and armeabi-v7a). Target API 36, 64-bit libraries aligned to 16 KB pages, and a
size under Play's limit are checked in that workflow. Upload no other build: without the engine, "Download a model" is
missing and the listing is wrong.

### The listing must not overclaim
- On-device models run on the phone's processor. Say that small models answer, and that speed depends on the phone.
  Nothing here has been timed on an ARM phone yet.
- Providers are OpenRouter, Groq and Anthropic, and no others: there is no field for a custom address.
- "Use my devices" (paired devices of the same owner) is off until switched on. The listing names it in one line.

### Data safety
Play counts data as **collected** when the app sends it off the phone, to anyone, and has no exception for "with the
user's own key". Prompts do go to the provider the user chose, so "no data collected" would be a wrong answer. We still
receive nothing, and the privacy policy says so.

| Question | Answer |
|---|---|
| Collect or share any of the required user data types? | **Yes** |
| Type | **Messages > Other in-app messages** (the prompts) |
| Collected or shared? | **Collected**. Not shared: the user starts each transfer and expects it (Play's exemption). |
| Processed ephemerally? | **No** (what a provider keeps is up to the provider) |
| Required or optional? | **Optional**: with a downloaded model, nothing is sent |
| Purpose | **App functionality** only |
| Encrypted in transit? | **Yes** (HTTPS only; mutual TLS between paired devices) |
| Can users ask for deletion? | **No** account and no data with us. Deleting on the phone is in the app; at a provider, through the provider. |

Source for the definitions: Play Console Help, "Provide information for Google Play's Data safety section".

Three invariants keep this honest, and each is a build-failing rule in
`CLAUDE.md`: no automatic egress; the app API binds `127.0.0.1` only, never
`0.0.0.0`; and every network event writes a ledger row.

### Permissions
The complete list in the release bundle. `app/ci/apk_policy.sh` fails the build if another one appears.

| Permission | Why | Play form? |
|---|---|---|
| `INTERNET` | Provider API calls, model downloads, and the local server itself. | No |
| `FOREGROUND_SERVICE` | Keep the local API server alive while other apps use it. | No |
| `FOREGROUND_SERVICE_SPECIAL_USE` | The declared type for that server. | **Yes, see below** |
| `POST_NOTIFICATIONS` | The server's notification. Asked for at the first Start. | No |
| `RECEIVE_BOOT_COMPLETED` | Start after a reboot, if the user turned that on (off by default). Also used by WorkManager to resume a download. | No |
| `ACCESS_NETWORK_STATE`, `WAKE_LOCK` | Added by WorkManager: "Wi-Fi only" downloads, and finishing one with the screen off. | No |
| `CAMERA` | Scanning the pairing code of another device of the user's. Asked for at that tap; optional. | No |

### Foreground service declaration
**The type is `specialUse`, and that is the right one.** The server listens for as long as the user leaves it on, often all
day. `dataSync` does not fit: it is for transfers, Android 15 and later stop it after 6 hours in a day, and it may not
start at boot. No other type describes a local server.

The manifest declares it (`.service.AsomService`) with the subtype property "Local-only (127.0.0.1) OpenAI-compatible model
routing daemon serving paired apps on this device".

Paste into the form (App content > Foreground service permissions > Special use):

> asom runs an API server on the phone's own loopback address (127.0.0.1). Other apps on the same phone, which the user has
> approved one by one, send it their AI requests, and it answers them with a model stored on the phone or with the user's
> own provider key. The user starts the server with a Start button, a quick-settings tile or a widget, sees it in an
> ongoing notification for as long as it runs, and stops it in the same places. It has to keep listening while asom itself
> is not on screen, because the requests come from the app the user is looking at. If the system stopped or delayed it,
> those apps would get a connection error in the middle of an answer. No other foreground service type describes a local
> server: the work is not a transfer or sync with an end (dataSync, shortService), and it is not media, location, a call
> or a connected device.

Play also asks for a short video: open asom, press Start, show the notification, switch to a paired app and send a request,
come back and press Stop.

### App access
- **All functionality available without special access.** Correct: the app needs
  the user's own provider keys, but it has no login of ours and nothing is gated
  behind an account. Review can open every screen. Give them nothing.
- **Do not put a real API key in a review note or a screenshot.**

### Content rating
- Category `Utility, Productivity, Communication, or Other`.
- **"Unrestricted internet browsing"** → No.
- Everything else No. Expected **Everyone**.

### Accessibility claim in the listing
The red/green invariant (owner is colourblind; semantic pair is violet `#8E7BFF`
and cyan `#35E0FF`, always with shape or label redundancy) is real and is stated in
the listing. Keep it true in the screenshots as well as the code.

## F-Droid
- ✅ Licence present. Declare **`NonFreeNet`** (the app's purpose is calling
  third-party provider APIs).
- The pure-JVM core builds on a bare JDK with no Android SDK, which makes the
  F-Droid build story unusually clean.

## Pre-submit checklist

- [ ] The four signing secrets are set and the signed-release run is green; upload its `.aab`.
- [ ] The privacy policy is live at the URL above, in the text of `privacy-policy.md`.
- [ ] Foreground service declaration and its video (text above).
- [ ] Data safety form as answered above.
- [ ] Screenshots: Status, the ledger, a paired app, Keys with **every key blurred**.
- [ ] Icon 512x512 (`fastlane/metadata/android/en-US/images/icon.png`) and a feature graphic 1024x500.
- [ ] `docs/DEVICE_CHECKS.md` done on a phone.
- [ ] The watch app (`:wear`) shares this application id and version code 1. It is not part of this upload; before it is,
      it needs a version code of its own.
