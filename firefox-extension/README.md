# Browser Bridge (Firefox Android Extension)

Firefox Android WebExtension that detects HLS streams on pages and talks to the Browser Bridge Android app via `http://127.0.0.1:8765`. Version 1.2, Manifest V2, vanilla JS.

## Setup

1. Load the extension in Firefox:
   - Go to `about:debugging#/runtime/this-firefox`
   - Click **"Load Temporary Add-on"**
   - Select `manifest.json` from this directory

2. Ensure the Browser Bridge Android app is running (server on `127.0.0.1:8765`).

## Pairing (automatic — no token entry)

You never type an auth token. Pairing is fully automatic:

1. On first use, the background script calls `GET /bootstrap` and receives a pairing nonce
2. It calls `POST /pair/init` with that nonce — the Android app shows an approval notification
3. **Tap Approve on the Android notification** (pair-init never auto-approves)
4. The background script polls `POST /pair` until the nonce is approved, then stores the credential in `chrome.storage.local`
5. On server restarts the stored token is re-verified automatically; a 401 triggers a fresh pairing cycle

## Usage

- **Connect**: verifies `/health` and the stored credential
- **Detected streams**: opening a page with HLS URLs (`master.m3u8`, `.m3u8`, `EXT-X-` manifests) auto-captures them via the content script + `webRequest`; they appear in the popup
- **Analyze**: sends `analyze_hls` (HTTP 202) — variant resolutions, audio/subtitle tracks show up in the popup and in `GET /status`
- **Download**: sends `download_hls` (HTTP 202, job id) — the Android app downloads the segments and remuxes a playable MP4; progress appears on the Android app's download cards and in `GET /status`

## Endpoints used

| Endpoint | Method | Description |
|---|---|---|
| `/health` | GET | Check the Android server is running |
| `/bootstrap` | GET | Get a pairing nonce (CORS-restricted to extension origins) |
| `/pair/init` | POST | Register the pairing request (triggers the Android approval notification) |
| `/pair` | POST | Exchange an approved nonce for the auth credential |
| `/status` | GET | Detected streams and download jobs (Bearer auth) |
| `/message` | POST | `analyze_hls` / `download_hls` (Bearer auth, returns 202) |

## Permissions

- `storage`: stores the auth credential locally
- `http://127.0.0.1/*`: direct communication with the Android server
- `http://localhost/*`: fallback for local server communication

## Lint

`web-ext lint`: 0 errors, 0 warnings, 0 notices.

```bash
cd firefox-extension
web-ext lint
```
