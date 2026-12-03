# Browser Bridge — Firefox Android ↔ Native App Communication POC

Bidirectional communication between a Firefox Android WebExtension and a standalone native Android app via a localhost HTTP server.

**Goal:** Prove that a Firefox Android extension can talk to an Android native app over `http://127.0.0.1:8765` — without GeckoView, without a custom browser.

---

## Project Structure

```
project/
  android-app/            # Kotlin + Jetpack Compose + NanoHTTPD + Room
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

| Method | Path        | Auth Required | Description                  |
|--------|-------------|---------------|------------------------------|
| GET    | /health     | No            | Server status & port         |
| GET    | /status     | Yes (Bearer)  | Paired state & stream count  |
| GET    | /bootstrap  | No            | Issue pairing nonce (CORS restricted) |
| POST   | /pair       | No            | Exchange nonce for credential |
| POST   | /message    | Yes (Bearer)  | Receive message, return reply|
| OPTIONS| *           | No            | CORS preflight               |

All responses are JSON with `Content-Type: application/json` and appropriate CORS headers.

---

## Security Features (Milestone 3 → 4)

### Pairing Flow
The app uses a **nonce-based pairing system** instead of manual token entry:

1. Extension calls `GET /bootstrap` → receives a unique pairing nonce
2. Extension sends nonce to Android via local broadcast
3. Android shows pairing notification; user taps to confirm
4. Android's `PairingManager` validates nonce (5-minute expiry, single-use)
5. On success, both sides store the same credential — no manual copy/paste needed

### Security Measures
- **Auto-generated credentials**: Random UUID paired per installation, never hardcoded
- **Nonce expiry**: Pairing nonces expire after 5 minutes
- **Single-use nonces**: Each nonce can only be used once
- **Constant-time comparison**: Auth tokens compared with `MessageDigest.isEqual()` to prevent timing attacks
- **Atomic state machine**: `PairingManager` tracks PENDING_APPROVAL → APPROVED → CONSUMED/EXPIRED states under `@Synchronized`; race conditions are impossible
- **Header allowlist**: `/analyze_hls` requests accept only whitelisted headers (`user-agent`, `referer`, `origin`, `accept`, `accept-language`, `accept-encoding`)
- **Token never exposed in UI**: The auth token is masked in the notification ("••••••••••••••••")
- **Localhost binding**: Server listens only on `127.0.0.1:8765`
- **Request size limit**: ~1 MB enforced on all POST bodies

### HLS Analysis Security
When analyzing HLS streams, the server only accepts specific headers that won't leak sensitive auth data through request forwarding.

### Async HLS Analysis (Milestone 4)
POST `/message` with `"type": "analyze_hls"` returns an immediate **HTTP 202 Accepted**. Analysis runs in a bounded thread pool (core=1, max=4, queue=10); results are pushed asynchronously to `DetectedStreamStore` and surfaced via `GET /status`. This prevents HTTP timeouts on long-running playlist parses while keeping concurrency safely limited.

---

## Android App

**Tech stack:** Kotlin, Jetpack Compose (Material 3), NanoHTTPD 2.3.1, Room Database (KSP).

### Key design decisions

- **Bind address:** `127.0.0.1` exclusively — never `0.0.0.0`. The server is unreachable from any other device or network interface.
- **Foreground service type:** `connectedDevice` — the correct type for a localhost-bound server communicating with another local app. Declared on API 34+; falls back gracefully on older versions.
- **Database:** Room with KSP annotation processor. Schema migration v1→v2 adds a unique index on `url` to prevent duplicate stream entries; JSON columns store variants/audio/subtitles using `org.json`.
- **HLS parser:** Pure Kotlin `HlsAnalyzer` class supports master/media playlists, EXT-X-MAP, EXT-X-BYTERANGE, EXT-X-DISCONTINUITY.
- **Connection pooling:** Shared `OkHttpClient` instance across all analyzer operations.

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

### WebExtension Architecture (Milestone 4)

The Firefox extension routes **all** network traffic through the background script via `chrome.runtime.sendMessage`. The popup makes zero direct `fetch()` calls. This follows WebExtension best practices:

- **Background script** (`background.js`) owns `fetch()`, handles auto-discovery, token verification, and all API calls
- **Popup script** (`popup.js`) communicates exclusively through `sendToBackground()` → `chrome.runtime.sendMessage`
- Extension reconnection after server restart is handled automatically via stored auth token in `chrome.storage.local`

---

## Testing the Flow

1. Install both apps on the same device/emulator
2. Open the Android app → tap **Start Integration** → server starts automatically
3. Open Firefox Android → install the extension → open its popup
4. The popup should auto-discover the server and initiate pairing
5. Approve the pairing request on the Android notification
6. Once paired, tap **Test Message** → verify the Android logcat shows `"Received message: id=msg_…"` and the popup displays the JSON response
7. Minimize the Android app → wait → repeat step 6 → confirm it still works (foreground service keeps the server alive)
8. Return to the Android app → tap **Stop Integration** → confirm the notification disappears and subsequent extension requests fail

### Observing logs

```bash
adb logcat -s BrowserBridge HlsAnalyzer
```

---

## Unit Tests

Run all unit tests from the project root:

```bash
cd android-app
./gradlew testDebugUnitTest
```

Current coverage (76 tests, all passing):
- **HlsAnalyzerTest** (18 tests): Master/media playlist parsing, variant/bandwidth/resolution extraction, subtitle and audio track groups, EXT-X-MAP, malformed playlist handling, JSON serialization
- **HttpServerTest** (18 tests): Real-socket HTTP integration — health/status/bootstrap/pair/message endpoints, CORS origin rejection, auth-before-shape-validation ordering, 202 Accepted status line, constant-time auth, malformed JSON handling
- **PairingManagerTest** (27 tests): Full nonce state machine — generation, approval, validation, expiry, single-use, concurrency safety, constant-time comparison
- **PairingIntegrationTest** (13 tests): End-to-end pairing flows — bootstrap→approve→pair, reject/invalidate/clear, server restart simulation, distinct nonces from simultaneous bootstraps

> Note: `HttpServerTest` runs the real NanoHTTPD server on an ephemeral localhost port with real `org.json` (added as a test dependency to shadow the Android stub) — no Robolectric needed.

---

## Compatibility Investigation Summary

Based on research into Mozilla documentation and Bugzilla:

| Concern | Finding |
|---------|---------|
| **Manifest version** | Use V2. MV3 is experimental on Android (Beta 120+); V2 is stable since Firefox 48. |
| **Host permissions** | Declare both `http://localhost/*` and `http://127.0.0.1/*` — they are treated as different origins by CORS. Do NOT include port numbers in the pattern (Firefox strips them anyway). |
| **CORS with host permissions** | With host_permissions granted, `fetch()` works for same-port requests even cross-origin. MV3 background scripts have a separate bug ([#2052000](https://bugzilla.mozilla.org/show_bug.cgi?id=2052000)) but popups (our case) work correctly. |
| **LNA blocking** | Android 14+ blocks local-network TCP unless the *calling app* holds `ACCESS_LOCAL_NETWORK`/`NEARBY_DEVICES`. This applies to the Android app, not Firefox. For Firefox itself, set `network.lna.block_insecure_contexts` to `false` in `about:config` if connections are silently dropped (fixed in Firefox 156). |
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

1. **No HTTPS.** The server is plaintext HTTP on localhost — acceptable for a POC but insufficient for anything exposed beyond the device.
2. **Single-session token rotation.** Restarting the Android app generates a new token; the extension must re-pair (automatically via bootstrap → pair → credential).
3. **Port assumed.** The extension assumes port 8765; consider making it configurable.
4. **No rate limiting.** The server processes all requests without throttling.
5. **Stream store capped at 50.** `DetectedStreamStore` keeps the 50 most recent analyzed streams; older entries are evicted.

---

## What This Is NOT

- Not a video downloader — HLS URLs are analyzed (variants, resolutions, tracks) but segments are never fetched or merged.
- Not a custom browser or GeckoView integration.
- Not production-grade security (no TLS, no session management beyond pairing nonces).

## Device Verification (Milestone 4)

Verified end-to-end on a physical device (Firefox 161, Android 15):

1. Android app starts → `ServerService` foreground, server on `127.0.0.1:8765`
2. Extension installed via `web-ext run` → auto-pairs through `/bootstrap` → `/pair/init` → `/pair` (no manual token entry)
3. Opening an HLS page in Firefox auto-detects M3U8 URLs (webRequest + content-script capture) → POSTs `analyze_hls` → HTTP 202 → Android analyzes (bounded pool) → results stored
4. `GET /status` (Bearer) returns analyzed streams with parsed variant resolutions (e.g. `1920x1080`, `1280x720`, `852x480`), audio/subtitle tracks
5. Cross-origin POSTs (e.g. `https://evil.com` Origin header) rejected with HTTP 403
6. `web-ext lint`: 0 errors, 0 warnings, 0 notices
