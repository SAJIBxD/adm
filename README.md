# Browser Bridge — Firefox Android ↔ Native App Communication POC

Bidirectional communication between a Firefox Android WebExtension and a standalone native Android app via a localhost HTTP server.

**Goal:** Prove that a Firefox Android extension can talk to an Android native app over `http://127.0.0.1:8765` — without GeckoView, without a custom browser.

---

## Project Structure

```
project/
  android-app/            # Kotlin + Jetpack Compose + NanoHTTPD
  firefox-extension/      # Manifest V2 WebExtension
  README.md               # This file
```

---

## Architecture

```
┌─────────────────────┐         HTTP          ┌──────────────────────────┐
│  Firefox Android    │ ←── fetch/XHR ─────→ │  ServerService           │
│  WebExtension       │                      │  (Foreground Service)    │
│  (popup.js)         │                      │                          │
└─────────────────────┘                      │  HttpServer (NanoHTTPD)   │
      ↑                                      │  bound to 127.0.0.1:8765  │
      │  chrome.storage.local                 └──────────────────────────┘
      │  (auth token persistence)                       ↑
      ↓                                               │ START_STICKY
┌─────────────────────┐                      ┌──────────────────┐
│  MainActivity (UI)  │ ←── bindService ──→ │  Foreground      │
│  • Start/Stop btn   │                      │  Notification    │
│  • Status display   │                      │  ("Browser Bridge │
│  • Token display    │                      │   Active")       │
└─────────────────────┘                      └──────────────────┘
```

### Protocol

**Extension → Android (POST /message):**
```json
{
  "type": "test_message",
  "id": "msg_1234567890",
  "timestamp": 1701500000000,
  "payload": { "message": "Hello from Firefox Android" }
}
```
Auth via `Authorization: Bearer <token>` header.

**Android → Extension (response):**
```json
{
  "success": true,
  "id": "msg_1234567890",
  "message": "Hello from Android",
  "timestamp": 1701500000001
}
```

---

## Endpoints

| Method | Path      | Auth Required | Description                  |
|--------|-----------|---------------|------------------------------|
| GET    | /health   | No            | Server status & port         |
| GET    | /status   | No            | Running flag + auth token    |
| POST   | /message  | Yes (Bearer)  | Receive message, return reply|
| OPTIONS| /message  | No            | CORS preflight               |

All responses are JSON with `Content-Type: application/json` and appropriate CORS headers.

---

## Android App

**Tech stack:** Kotlin, Jetpack Compose (Material 3), NanoHTTPD 2.3.1, Foreground Service.

### Key design decisions

- **Bind address:** `127.0.0.1` exclusively — never `0.0.0.0`. The server is unreachable from any other device or network interface.
- **Foreground service type:** `connectedDevice` — the correct type for a localhost-bound server communicating with another local app. Declared on API 34+; falls back gracefully on older versions.
- **Auth token:** Randomly generated UUID per server start, returned by `/status`, required as `Authorization: Bearer` on `/message`.
- **Request size limit:** ~1 MB enforced in `handleMessagePost()`.
- **CORS:** Preflight handled; `Access-Control-Allow-Headers` includes both `Content-Type` and `Authorization` so the extension can send authenticated requests across origins.

### Building

Open `android-app/` in Android Studio (Ladybug 2024.2+). Sync Gradle and run.

Or from the command line:
```bash
cd android-app
./gradlew assembleDebug
```

The APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

### Permissions declared

- `INTERNET` — needed for localhost binding on Android
- `ACCESS_NETWORK_STATE` — informational only
- `FOREGROUND_SERVICE` — mandatory on all Android versions
- `FOREGROUND_SERVICE_CONNECTED_DEVICE` — API 34+, prevents ANR auto-kill

---

## Firefox Extension

**Tech stack:** Manifest V2, vanilla JS + CSS.

### Installation

1. Open Firefox Android → `about:debugging#/runtime/this-firefox`
2. Tap **"Load Temporary Add-on"**
3. Navigate to `firefox-extension/manifest.json` and select it
4. The extension icon appears next to the URL bar — tap it to open the popup

### Required permissions

```json
"http://localhost/*",
"http://127.0.0.1/*"
```
These are granted automatically on Firefox Android (no user prompt). They must be present in `manifest.json` *before* any `fetch()` call.

### Known compatibility notes

- Uses `chrome.*` storage API for broad Firefox Android version support
- 5-second timeout on every request with clear error messaging
- Token persisted in `chrome.storage.local` (falls back to `localStorage` if unavailable)

---

## Testing the Flow

1. Install both apps on the same device/emulator
2. Open the Android app → tap **Start Integration** → note the auth token and port
3. Open Firefox Android → install the extension → open its popup
4. Paste the auth token → tap **Connect** (should show green "Connected")
5. Tap **Test Message** → verify the Android logcat shows `"Received message: id=msg_…"` and the popup displays the JSON response
6. Minimize the Android app → wait → repeat step 5 → confirm it still works (foreground service keeps the server alive)
7. Return to the Android app → tap **Stop Integration** → confirm the notification disappears and subsequent extension requests fail

### Observing logs

```bash
adb logcat -s BrowserBridge
```

---

## Compatibility Investigation Summary

Based on research into Mozilla documentation and Bugzilla:

| Concern | Finding |
|---------|---------|
| **Manifest version** | Use V2. MV3 is experimental on Android (Beta 120+); V2 is stable since Firefox 48. |
| **Host permissions** | Declare both `http://localhost/*` and `http://127.0.0.1/*` — they are treated as different origins by CORS. Do NOT include port numbers in the pattern (Firefox strips them anyway). |
| **CORS with host permissions** | With host_permissions granted, `fetch()` works for same-port requests even cross-origin. MV3 background scripts have a separate bug ([#2052000](https://bugzilla.mozilla.org/show_bug.cgi?id=2052000)) but popups (our case) work correctly. |
| **LNA blocking** | Android 17 blocks local-network TCP unless the *calling app* holds `ACCESS_LOCAL_NETWORK`/`NEARBY_DEVICES`. This applies to the Android app, not Firefox. For Firefox itself, set `network.lna.block_insecure_contexts` to `false` in `about:config` if connections are silently dropped (fixed in Firefox 156). |
| **Background operation** | Tested conceptually — the foreground service with `START_STICKY` ensures the server survives app UI closure. Actual device testing required for confirmation. |

**Sources:**
- [Mozilla Discourse: Welcome, Android extension devs!](https://discourse.mozilla.org/t/welcome-android-extension-devs/122814)
- [MDN: host_permissions](https://developer.mozilla.org/en-US/docs/Mozilla/Add-ons/WebExtensions/manifest.json/host_permissions)
- [MDN: permissions](https://developer.mozilla.org/en-US/docs/Mozilla/Add-ons/WebExtensions/manifest.json/permissions)
- [Bug #1880600](https://bugzilla.mozilla.org/show_bug.cgi?id=1880600) — MV3 host_permissions not auto-enabled on AMO
- [Bug #2052000](https://bugzilla.mozilla.org/show_bug.cgi?id=2052000) — Granted host_permissions don't exempt background fetch from CORS
- [Bug #2053432](https://bugzilla.mozilla.org/show_bug.cgi?id=2053432) — Android 17 OS-level local network blocking
- [Bug #2059274](https://bugzilla.mozilla.org/show_bug.cgi?id=2059274) — LNA prompts not firing on insecure contexts
- [extension-workshop: Developing extensions for Firefox for Android](https://extensionworkshop.com/documentation/develop/developing-extensions-for-firefox-for-android)

---

## Known Limitations

1. **No auto-detection of the server.** The extension requires the user to manually enter the auth token shown by the Android app. A more polished version could use mDNS/Bonjour or a QR code to exchange this information.
2. **Firefox LNA restriction.** On Android 14+ devices running Firefox 155 or earlier, localhost fetches may be blocked until `network.lna.block_insecure_contexts` is set to `false` in `about:config`. Workaround documented above.
3. **Port hardcoded in extension.** The extension assumes port 8765. In production, consider reading it from `/status` or making it configurable in the popup.
4. **No HTTPS.** The server is plaintext HTTP on localhost — acceptable for a POC but insufficient for anything exposed beyond the device.
5. **Single-session token rotation.** Restarting the Android app generates a new token; the extension must re-enter it.

---

## What This Is NOT

- Not a video downloader.
- Not a custom browser or GeckoView integration.
- Not production-grade security (no rate limiting, no TLS, no session management beyond a static token).
- Not tested on real hardware — the flow is sound but actual device verification is needed before relying on it.
