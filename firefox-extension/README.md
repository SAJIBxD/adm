# Browser Bridge Test

Firefox Android WebExtension that communicates with a local Android HTTP server via http://127.0.0.1:8765.

## Setup

1. Load the extension in Firefox:
   - Go to `about:debugging`
   - Click "This Firefox" → "Load Temporary Add-on"
   - Select `manifest.json` from this directory

2. Ensure your Android app is running on `http://127.0.0.1:8765`

## Usage

- **Connect**: Tests the `/health` endpoint to verify the Android server is reachable
- **Test Message**: Sends a POST to `/message` with a test payload and your auth token
- **Auth Token**: Enter the token shown by your Android app; it's stored locally for future runs

## Endpoints

| Endpoint | Method | Description |
|---|---|---|
| `/health` | GET | Check if the Android server is running |
| `/message` | POST | Send a message with auth token |

## Permissions

- `storage`: Stores the auth token locally
- `http://127.0.0.1/*`: Direct communication with the Android server
- `http://localhost/*`: Fallback for local server communication