# Vani – voice & automation assistant (Android, Kotlin, Compose)

> **Status: complete source, never compiled.** It was written in an environment with no access to Google's Maven repository, so it has not been built or run. Expect to fix some compile errors on first build. See the feature table at the bottom.

## UI
The screens are HTML (`app/src/main/assets/ui/index.html`) shown in a WebView and wired to the native code through a JSON bridge (`ui/WebBridge.kt`). Accessibility, speech, wake word, overlays, Gemini and storage stay native. See `design/README.md` for editing and preview. The older Compose screens are still in the source but are no longer used.

## Decisions
- minSdk 26, targetSdk/compileSdk 35, Kotlin 2.0.21, AGP 8.7.3, Gradle 8.11.1, Compose BOM 2024.12.01, Hilt 2.52, Room 2.6.1, DataStore 1.1.1, OkHttp 4.12. Versions are in `gradle/libs.versions.toml`; bump them if your Android Studio asks.
- Wake word: **Picovoice Porcupine** (`porcupine-android:3.0.2`, version unverified). Chosen over openWakeWord because openWakeWord has no ready Android SDK (you'd hand-wire TFLite mel/embedding models). Porcupine needs a free AccessKey and a trained `.ppn`.
- DI is Hilt for ViewModels and singletons. `VaniApp.get(ctx)` gives services access to the same singletons.
- Overlays (status pill, recorder bubble) use `TYPE_ACCESSIBILITY_OVERLAY`, so they need no overlay permission while the accessibility service is on.
- API key is encrypted with an AES-GCM key held in Android Keystore and stored in DataStore. It is never exported or logged.
- Gemini model: default `gemini-3.5-flash-lite` as you asked. **I could not confirm that name exists.** "Save & test" loads the real ListModels list; if the saved model isn't in it, the app switches to a flash-lite (or flash) model from your list and tells you.

## Build
1. Android Studio (Ladybug+) or JDK 17 + Android SDK 35.
2. `./gradlew assemblePersonalDebug` (APK in `app/build/outputs/apk/personal/debug/`), or `assemblePlayDebug`.
3. `./gradlew testPersonalDebugUnitTest` for unit tests.
4. Install: `adb install -r app/build/outputs/apk/personal/debug/app-personal-debug.apk`.
5. GitHub Actions: push to GitHub; `.github/workflows/build.yml` builds both flavors and uploads the APKs.

Flavors: `personal` declares `QUERY_ALL_PACKAGES` (lists every app; Google Play does not allow it for this use). `play` omits it and sees launcher apps only through `<queries>`. Google Play also restricts AccessibilityService for general automation; use `personal` for sideloading.

## Setup
- **Gemini key:** aistudio.google.com → API keys → paste in Settings > Gemini → Save & test.
- **Wake word “Vani”:** Vani doesn't ship a model. 1) console.picovoice.ai → copy your AccessKey. 2) Porcupine → English → type “Vani” → Train → download for **Android** (`.ppn`). 3) Settings > Wake word: paste key, Import .ppn, switch on. Changing the word means training and importing a new `.ppn`. If key or file is missing the service stops and says so; every other trigger keeps working.
- **Accessibility:** Settings > Permissions > Accessibility service → enable “Vani automation”. On Android 13+ sideloaded apps may need App info > ⋮ > “Allow restricted settings” first.
- **Default assistant:** Settings > Triggers. **Quick Settings tile:** add “Vani” in tile editor.
- Power button cannot be a trigger on Android.

## Real-device checklist
1. Install, open, switch themes, 320dp width + largest font: no sideways scroll or clipping.
2. Add an app from the picker; add a debug package by hand.
3. Grant mic; tap the mic; speak; confirm text appears and silence timer matches the setting (try 0.5 s, 5 s; keep talking after a pause).
4. Enable accessibility; record an action in a simple app; review, mark a variable, save; run it; confirm Run is disabled until inputs are filled.
5. Typed command “open <app>” runs without Gemini.
6. “call <alias>” with and without CALL_PHONE.
7. Gemini: Save & test; a command with no local match shows a plan, needs approval; Stop aborts mid-run.
8. Risky step (e.g. “send”) asks for confirmation.
9. Volume Down ×2 triggers listening; floating button; tile; wake word after importing key and `.ppn`; wake word keeps working after screen off (battery exemption).
10. Export then import JSON on a fresh install.
11. Secure screens (banking apps, passwords) must not be recorded.

## Final feature table
| Feature | Status |
|---|---|
| Gradle project, wrapper, flavors, CI workflow | Built, untested |
| 4-tab UI, themes, rings, wave grid, reduced motion | Built, untested |
| Installed apps + icons, manual package, search | Built, untested |
| Action builder with typed steps, Test, timeout, retries | Built, untested |
| Input variables, Run disabled until filled | Built, unit-tested logic |
| Executor + fake-tree tests | Built; tests never run |
| Recorder (taps, long-press, text, scroll, app switch, pauses) | Built, untested |
| Recorder: swipes and Back | **Not possible** automatically; add manually |
| Password fields never recorded | Built, untested |
| Local commands, contact shortcuts | Built, logic unit-tested |
| Speech with own silence timer | Built, untested |
| Wake word (Porcupine) | Built, untested; needs your key + `.ppn` |
| Volume keys, tile, assistant, floating button | Built, untested |
| Power-button trigger | **Not possible** |
| Gemini Save & test, ListModels, JSON plan, validation, approval | Built, untested |
| Chat function calling, approval before save | Built, untested |
| Permissions checklist (core + contacts + phone) | Built, untested |
| Other optional permissions (SMS, calendar, location, …) | **Not built** (no feature uses them) |
| Encrypted key, risky-action confirmation, no secret logging | Built, untested |
| Versioned JSON export/import | Built, untested |
| Debug APK | **Not produced** (no build possible here) |

## Free wake word (openWakeWord)
Settings > Wake word > Engine > openWakeWord (free). No account or key. Copy `melspectrogram.tflite`, `embedding_model.tflite` and your wake word `.tflite` into `app/src/main/assets/oww/` and rebuild (see the README.txt in that folder). While it runs, the notification shows the live score; raise or lower the threshold from Settings. Train the "Vani" model with openWakeWord's Colab training notebook (synthetic speech, no recordings needed).

## Live is the only engine
Wake word, volume keys, floating button, tile, assistant gesture and the mic all start Live mode (the same trigger ends it). Chat, teaching, tasks and phone control all go through Live; the Chat tab is its transcript and also accepts typed messages. Questions are answered by opening a web search in your default browser and reading the results, so they need the screen on. Apps can only be driven while the phone is unlocked (a PIN cannot be entered by Vani).
