# Browser Bridge — Firefox Android ↔ Native Android HLS Downloader

Bidirectional communication between a Firefox Android WebExtension and a standalone native Android app via a localhost HTTP server — including real HLS video downloads: the extension detects and analyzes streams, the Android app downloads the segments and remuxes them into a playable MP4.

**Design:** A Firefox Android extension talks to an Android native app over `http://127.0.0.1:8765` — without GeckoView, without a custom browser. The extension stays responsible for detection; all downloading and media processing happens inside the Android app.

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
│  (background.js)    │                      │                          │
└─────────────────────┘                      │  HttpServer (NanoHTTPD)   │
      ↑                                      │  bound to 127.0.0.1:8765  │
      │  chrome.storage.local                └──────────────────────────┘
      │  (auth token persistence)                       ↑
      ↓                                               │ START_STICKY
┌─────────────────────┐   ┌───────────────────────────────────────┐
│  MainActivity (UI)  │   │  HLS pipeline (in-app):                │
│  • Start/Stop btn   │   │  HlsMasterParser → HlsQualitySelector  │
│  • Status display   │   │  → HlsSegmentParser → parallel         │
│  • Download list    │   │  HlsSegmentDownloader → HlsRemuxer     │
│    & cancel buttons │   │  (MP4, sample-copy — never transcodes) │
└─────────────────────┘   └───────────────────────────────────────┘
```

### Roles

- **Extension**: detects HLS URLs on pages (webRequest + content script), reports them for analysis, and can trigger downloads. It never fetches segments.
- **Android app**: runs the server, the HLS pipeline (parse → select → download → remux), Room persistence for jobs, and a Compose UI showing detected streams and download jobs with progress.

### Protocol

**Extension → Android (POST /message):**
```json
{
  "type": "analyze_hls",
  "id": "msg_1234567890",
  "timestamp": 1701500000000,
  "payload": {
    "url": "https://example.com/stream/master.m3u8",
    "headers": { "referer": "https://example.com/page", "user-agent": "…" }
  }
}
```
Auth via `Authorization: Bearer <token>` header. `type` is `analyze_hls` (returns **202** immediately, results land in `/status`) or `download_hls` (returns **202** with a job id; progress via `/status`).

**Android → Extension (response):**
```json
{
  "success": true,
  "id": "msg_1234567890",
  "message": "…",
  "timestamp": 1701500000001
}
```

---

## Endpoints

| Method | Path        | Auth Required | Description                  |
|--------|-------------|---------------|------------------------------|
| GET    | /health     | No            | Server status & port         |
| GET    | /status     | Yes (Bearer)  | Paired state, detected streams, download jobs |
| GET    | /bootstrap  | No            | Issue pairing nonce (CORS restricted) |
| POST   | /pair/init  | No            | Register pairing request → triggers Android approval notification |
| POST   | /pair       | No            | Exchange approved nonce for credential |
| POST   | /message    | Yes (Bearer)  | `analyze_hls` / `download_hls` (both return 202) |
| OPTIONS| *           | No            | CORS preflight               |

All responses are JSON with `Content-Type: application/json` and appropriate CORS headers.

---

## Security Features (Milestone 4)

### Pairing Flow
The app uses a **nonce-based pairing system** instead of manual token entry:

1. Extension calls `GET /bootstrap` → receives a unique pairing nonce
2. Extension calls `POST /pair/init` with the nonce → Android shows a pairing notification
3. **Pair-init never auto-approves.** The nonce stays `PENDING_APPROVAL` until the user explicitly taps **Approve** on the Android notification
4. Extension polls `POST /pair` with the nonce; Android's `PairingManager` validates it (5-minute expiry, single-use) and issues the credential only after explicit approval
5. On success, both sides store the same credential — no manual copy/paste needed

### Security Measures
- **Explicit user approval**: a credential is issued only after the user taps Approve on the pairing notification; unapproved/rejected nonces return 401 from `/pair`
- **Auto-generated credentials**: random token per pairing, never hardcoded
- **Nonce expiry**: pairing nonces expire after 5 minutes
- **Single-use nonces**: each nonce can only be used once; reuse returns 401
- **Constant-time comparison**: auth tokens compared with `MessageDigest.isEqual()` to prevent timing attacks
- **Atomic state machine**: `PairingManager` tracks PENDING_APPROVAL → APPROVED → CONSUMED/EXPIRED states under `@Synchronized`; race conditions are impossible
- **Header allowlist**: `/analyze_hls` and `/download_hls` requests accept only whitelisted headers (`user-agent`, `referer`, `origin`, `accept`, `accept-language`, `accept-encoding`), nested under `payload.headers`
- **Token never exposed in UI**: the auth token is masked in the notification ("••••••••••••••••")
- **Localhost binding**: server listens only on `127.0.0.1:8765`
- **Request size limit**: ~1 MB enforced on all POST bodies

### Async HLS Analysis
POST `/message` with `"type": "analyze_hls"` returns an immediate **HTTP 202 Accepted**. Analysis runs in a bounded thread pool (core=1, max=4, queue=10); results are pushed asynchronously to `DetectedStreamStore` and surfaced via `GET /status`. This prevents HTTP timeouts on long-running playlist parses while keeping concurrency safely limited.

---

## HLS Downloading (Milestone 4, Phase 2–3)

POST `/message` with `"type": "download_hls"` and a stream URL starts a real download:

1. **Analyze** — fetch the manifest, parse as master playlist (`HlsMasterParser`); a media playlist is treated as a single-variant stream
2. **Select quality** — `HlsQualitySelector` picks a variant (default: highest; `HIGHEST` / `LOWEST` / `MATCH_HEIGHT`)
3. **Parse segments** — `HlsSegmentParser` reads the media playlist, including `EXT-X-MAP` (fMP4 init segments), `EXT-X-BYTERANGE`, and `EXT-X-DISCONTINUITY`
4. **Download** — `HlsSegmentDownloader` fetches segments with bounded parallelism, per-segment retries, `.part` + rename atomic writes, and skip-existing resumption (an interrupted download resumes by re-running `download_hls`)
5. **Remux** — `HlsRemuxer` merges the ordered TS/fMP4 segments into a single MP4 with `MediaMuxer` — **sample copy only, never transcodes**

### What the pipeline refuses
- **Encrypted streams** (AES-128 / SAMPLE-AES `EXT-X-KEY`) — rejected before any segment fetch. No DRM circumvention.
- **Live streams** — rejected (no `EXT-X-ENDLIST`).

### Jobs and persistence
- Every download is a Room row (`download_jobs`, schema v3): `QUEUED → RUNNING → COMPLETED / FAILED / CANCELLED`, with per-job phase (`DOWNLOADING`, `REMUXING`), progress, and error strings
- Unfinished jobs are restored on service start (`restorePendingJobs`) after process death
- Job output lands in the app's external files dir: `Android/data/com.example.browserbridge/files/downloads/<file>.mp4`
- `/status` projects the full job list (`downloadJobs` array: id, url, fileName, status, phase, progress, error, outputPath)
- The UI shows download cards with progress and Cancel buttons
- A soft cap of **8 concurrent downloads** returns 503; a duplicate URL returns 409

---

## Android App

**Tech stack:** Kotlin, coroutines + Flow, Jetpack Compose (Material 3), NanoHTTPD 2.3.1, Room Database (KSP), OkHttp.

### Key design decisions

- **Bind address:** `127.0.0.1` exclusively — never `0.0.0.0`. The server is unreachable from any other device or network interface.
- **Foreground service type:** `dataSync` — appropriate for a localhost-bound server exchanging data with another app on the same device.
- **Database:** Room with KSP annotation processor. Migration v1→v2 adds a unique index on `url` for detected streams; v2→v3 adds `download_jobs`. JSON columns store variants/audio/subtitles using `org.json`.
- **HLS parser:** Pure Kotlin `HlsAnalyzer` supports master/media playlists, `EXT-X-MAP`, `EXT-X-BYTERANGE`, `EXT-X-DISCONTINUITY`; the download pipeline reuses the same parsing model.
- **Connection pooling:** shared `OkHttpClient` across analyzer and downloader.
- **No giant classes:** each pipeline stage is its own class under `hls/` (`HlsMasterParser`, `HlsQualitySelector`, `HlsSegmentParser`, `HlsSegmentDownloader`, `HlsRemuxer`, `HlsDownloadCoordinator`), orchestrated by `DownloadManager` which persists job state.

### Building

Open `android-app/` in Android Studio (Ladybug 2024.2+). Sync Gradle and run.

Or from the command line:
```bash
cd android-app
./gradlew assembleDebug
```

The APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

### Permissions declared

- `INTERNET` — needed for localhost binding and segment downloads
- `ACCESS_NETWORK_STATE` — informational only
- `FOREGROUND_SERVICE` — mandatory on all Android versions
- `FOREGROUND_SERVICE_DATA_SYNC` — API 34+, required for the `dataSync` service type
- `POST_NOTIFICATIONS` — Android 13+; **required for the pairing approval notification to appear**. The app requests it at launch; without it pairing cannot complete.

---

## Firefox Extension

**Tech stack:** Manifest V2, vanilla JS + CSS (v1.2).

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

### WebExtension Architecture

The Firefox extension routes **all** network traffic through the background script via `chrome.runtime.sendMessage`. The popup makes zero direct `fetch()` calls. This follows WebExtension best practices:

- **Background script** (`background.js`) owns `fetch()`: server discovery, the bootstrap → pair/init → poll `/pair` flow, token verification, `analyze_hls` on detected streams, and `download_hls` requests from the popup
- **Content script** (`content.js`) captures HLS URLs (`document_idle`, all frames) and reports them via `cs_ready` / `hls_urls_captured` → `reportHlsUrl()`
- **Popup script** (`popup.js`) communicates exclusively through `sendToBackground()` → `chrome.runtime.sendMessage`, and offers per-stream Analyze and Download buttons
- Reconnection after server restart is automatic: the stored auth token in `chrome.storage.local` is re-verified; a 401 triggers a fresh pairing cycle. No manual token entry anywhere.

---

## Testing the Flow

1. Install both apps on the same device/emulator
2. Open the Android app → allow notifications when prompted → the server starts automatically
3. Open Firefox Android → load the extension → open its popup on any page
4. The popup auto-discovers the server and starts pairing
5. **Approve the pairing request on the Android notification** (pair-init never auto-approves)
6. Browse to a page with an HLS stream → detected URLs appear in `/status` and the popup
7. Tap **Analyze** for variant/resolution info, or **Download** to start an HLS job
8. Watch progress on the download card / `GET /status` → on completion the MP4 is at `Android/data/com.example.browserbridge/files/downloads/`

### Observing logs

```bash
adb logcat -s BrowserBridge HlsAnalyzer HlsDownload
```

---

## Unit Tests

Run all unit tests from the project root:

```bash
cd android-app
./gradlew testDebugUnitTest
```

Current coverage (152 tests, all passing):
- **HlsAnalyzerTest** (18): master/media playlist parsing, variant/bandwidth/resolution extraction, subtitle and audio track groups, `EXT-X-MAP`, malformed playlist handling, JSON serialization
- **HlsMasterParserTest** (7): master playlist variants, bandwidth regex (ignores `AVERAGE-BANDWIDTH`), single-variant fallbacks
- **HlsSegmentParserTest** (17): media playlists, segment ordering, init segments, byterange, discontinuity, encrypted-stream rejection
- **HlsQualitySelectorTest** (9): HIGHEST/LOWEST/MATCH_HEIGHT policies, policy validation
- **HlsSegmentDownloaderTest** (14): parallel downloads, ordering, retries, `.part` atomicity, resumption
- **HlsRemuxerTest** (6): remux contract on JVM (framework classes exercised on-device)
- **HlsDownloadCoordinatorTest** (4): end-to-end state transitions ANALYZING → DOWNLOADING → REMUXING → COMPLETED/FAILED
- **HttpServerTest** (31): real-socket HTTP integration — health/status/bootstrap/pair/pair-init/message endpoints, pairing approval gating (401 before approval), `download_hls` validation (400/409/503), header allowlist, CORS origin rejection, auth-before-shape-validation ordering, 202 Accepted status line, constant-time auth, malformed JSON handling
- **PairingManagerTest** (33): full nonce state machine — generation, approval, validation, expiry, single-use, concurrency safety, constant-time comparison
- **PairingIntegrationTest** (13): end-to-end pairing flows — bootstrap→init→approve→pair, reject/invalidate/clear, server restart simulation, distinct nonces from simultaneous bootstraps

> Note: `HttpServerTest` runs the real NanoHTTPD server on an ephemeral localhost port with real `org.json` (added as a test dependency to shadow the Android stub) — no Robolectric needed. `MediaMuxer`/`MediaExtractor` remux paths are Android-framework classes, verified on-device rather than in JVM tests.

---

## Compatibility Investigation Summary

Based on research into Mozilla documentation and Bugzilla:

| Concern | Finding |
|---------|---------|
| **Manifest version** | Use V2. MV3 is experimental on Android (Beta 120+); V2 is stable since Firefox 48. |
| **Host permissions** | Declare both `http://localhost/*` and `http://127.0.0.1/*` — they are treated as different origins by CORS. Do NOT include port numbers in the pattern (Firefox strips them anyway). |
| **CORS with host permissions** | With host_permissions granted, `fetch()` works for same-port requests even cross-origin. MV3 background scripts have a separate bug ([#2052000](https://bugzilla.mozilla.org/show_bug.cgi?id=2052000)) but popups (our case) work correctly. |
| **LNA blocking** | Android 14+ blocks local-network TCP unless the *calling app* holds `ACCESS_LOCAL_NETWORK`/`NEARBY_DEVICES`. This applies to the Android app, not Firefox. For Firefox itself, set `network.lna.block_insecure_contexts` to `false` in `about:config` if connections are silently dropped (fixed in Firefox 156). |
| **Background operation** | The foreground service with `START_STICKY` keeps the server and active downloads alive after the UI is closed; verified on device. |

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
2. **Port assumed.** The extension assumes port 8765; consider making it configurable.
3. **No rate limiting.** The server processes all requests without throttling (downloads are capped at 8 concurrent jobs).
4. **Stream store capped at 50.** `DetectedStreamStore` keeps the 50 most recent analyzed streams; older entries are evicted.
5. **Encrypted/live HLS not supported** — AES-128/SAMPLE-AES streams and live windows are rejected by design (no DRM circumvention).
6. **Remux is sample-copy only** — streams with codecs unsupported by `MediaMuxer`'s MP4 writer will fail remux rather than transcode.

## What This Is NOT

- Not a DRM circumvention tool — encrypted HLS is refused, never decrypted.
- Not a transcoder — segments are sample-copied into MP4, never re-encoded.
- Not a custom browser or GeckoView integration.
- Not production-grade security (no TLS, no session management beyond pairing nonces).

## Device Verification (Milestone 4)

Verified end-to-end on a physical device (Firefox 161, Android 15):

1. Android app starts → `ServerService` foreground, server on `127.0.0.1:8765`
2. Extension installed via `web-ext run` → pairs through `/bootstrap` → `/pair/init` → user approval on the notification → `/pair` (no manual token entry); pair-init is verified **not** to auto-approve
3. Opening an HLS page in Firefox auto-detects M3U8 URLs (webRequest + content-script capture) → POSTs `analyze_hls` → HTTP 202 → Android analyzes (bounded pool) → results stored
4. `GET /status` (Bearer) returns analyzed streams with parsed variant resolutions (e.g. `1920x1080`, `1280x720`, `852x480`), audio/subtitle tracks, and the `downloadJobs` array
5. Cross-origin POSTs (e.g. `https://evil.com` Origin header) rejected with HTTP 403
6. `web-ext lint`: 0 errors, 0 warnings, 0 notices
