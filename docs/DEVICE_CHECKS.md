# Device checks before the Play upload

Twelve checks on your phone, the most important first. If 1 to 6 pass, the app is fit for closed testing. CI has built
and tested this build on emulators; nothing here has run on a real phone yet.

**You need:** the signed app (from the "Signed release" run, or from the Play test link), one key from OpenRouter, Groq or
Anthropic, about 2 GB free, and an app that can use asom (Fonebrew, Runout, or the sample client from this repo).

| # | Do this | It passes when |
|---|---|---|
| 1 | **First run.** Install fresh and open it. | Nothing asks for a permission. Status shows "One place for AI on this phone" with two buttons, and both lead somewhere. |
| 2 | **Pair an app.** Press Start and allow notifications. In the other app, choose asom. | A sheet names the right app. After Approve, that app says it is connected, and More > Hotspot lists it as paired. |
| 3 | **Cloud answer.** Add your key under Keys. Ask something from the other app. | The answer arrives. The top row in Ledger shows ▲ cloud, the provider you chose, the model and a small cost. |
| 4 | **Answer on the phone.** In Models, download the one marked "starter model for this device", on Wi-Fi. Press Load & verify, then Try. Turn on airplane mode and Send. | It answers with no connection and shows ● this device. Note how many seconds the first word takes: this engine has never run on a real phone. |
| 5 | **Stop and start.** Press Stop, ask from the other app, press Start, ask again. | Stopped: the other app says asom is unavailable and does not crash. Started: it answers without pairing again. |
| 6 | **Revoke.** In Hotspot press Revoke, then ask from the other app. | The next request is refused at once. Pairing again needs your approval. |
| 7 | **A long idle.** Leave asom running with the screen off for an hour, then ask from the other app. | It still answers. If not, press "Battery settings" on Status, allow asom, and try once more. |
| 8 | **Restart the phone**, with "Start on boot" off, then again with it on. | Off: asom stays stopped. On: its notification is there without opening the app. |
| 9 | **A broken download.** Start a second model, turn Wi-Fi off halfway, leave the app, turn Wi-Fi on. | It goes on from where it was, or offers Resume. Ledger has a row for each connection. |
| 10 | **Widgets and tile.** Add the "asom daemon" and "Left the device today" widgets and the quick-settings tile. | Start and Stop work from the widget and the tile, and all three agree with Status. A tap opens the right screen. |
| 11 | **Edges and back.** Open Keys, tap the last key field, then swipe back three times. | The keyboard does not cover the field, nothing hides under the bars, and back goes to More, then Status, then out. |
| 12 | **Without colour.** Look over every screen and widget. | You can tell each state from its shape and word alone. |

For the Play form, record a video of check 2 with one request: open asom, Start, the notification, the other app asking,
back to asom, Stop.

The older `QA_V1.md` and `docs/DEVICE_CHECKLIST_P*.md` go deeper. They were written before the engine, so where they expect
`501 LOCAL_ENGINE_ABSENT`, a version-1 test catalogue or a token on Status, this page is the newer one.
