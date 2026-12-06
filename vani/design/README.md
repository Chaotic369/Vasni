# Vani UI

The in-app screens are **HTML**: `app/src/main/assets/ui/index.html` (one file: CSS at the top, markup in the middle, logic at the bottom).
`vani-ui-demo.html` here is the original simulated design, kept only as a visual reference.

## Edit and preview
1. **Desktop browser:** open `app/src/main/assets/ui/index.html` in Chrome. With no phone bridge it runs in *preview mode* with a few sample items and an amber banner. Nothing in preview mode exists inside the real app.
2. **Live on the phone (debug build):** open `chrome://inspect` on your computer, inspect Vani's WebView, edit styles in DevTools.
3. **Without rebuilding the APK:** `adb push index.html /sdcard/Android/data/com.vani.app/files/ui/index.html`, then Settings > About & UI > Reload UI. The app prefers that file over the bundled one. "Reset to bundled" deletes it.
4. **Rebuild:** edit the asset and build as usual.

## How the HTML talks to the phone
`native(method, args)` returns a Promise (see `WebBridge.kt` for the method list). Native pushes events with `window.__vani.ev(name, data)`; handlers are in the `EV` object. Buttons use `data-a="name"` and call `ACT.name`.
