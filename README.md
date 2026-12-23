# Freefall Offline for Android (Hardened Privacy Build)

A **100% offline, zero-data-sharing** Android build inspired by [walidboulanouar/freefall](https://github.com/walidboulanouar/freefall) (`MIT` license).

## What was removed & hardened in `v0.3.0-android.2`
- **`INTERNET` and `ACCESS_NETWORK_STATE` permissions REMOVED** — Android OS enforces that zero bytes can leave your phone.
- **Cloud AI code (Gemini / OpenAI / OpenRouter) & API key storage REMOVED.**
- **WebSocket Brain client (`okhttp3`) REMOVED.**
- **Screen capture (`MediaProjection` / `FOREGROUND_SERVICE_MEDIA_PROJECTION`) REMOVED** — no screen pixels are ever captured.
- **`QUERY_ALL_PACKAGES` permission REMOVED.**
- **Cloud backup & device-to-device transfer DISABLED** (`allowBackup="false"` + `data_extraction_rules.xml`).
- **Cleartext HTTP/WS traffic BLOCKED** (`usesCleartextTraffic="false"` + `network_security_config.xml`).
- **`FLAG_SECURE` enabled** on Freefall's own window to block screenshots/recording of the app.
- **On-device speech only** (`createOnDeviceSpeechRecognizer` on Android 12+, `EXTRA_PREFER_OFFLINE=true`).
- **`PrivacyGuard` active**:
  - Blocks reading and actions inside banking, UPI/payment, wallet, crypto, authenticator, and password-manager apps (Google Pay, PhonePe, Paytm, BHIM, CRED, HDFC, ICICI, SBI, Axis, Kotak, PayPal, Bitwarden, 1Password, KeePass, Authy, Google Authenticator, etc.).
  - Redacts `isPassword` fields (and their descendants), OTPs, CVV/PIN codes, card numbers, UPI IDs, PAN, Aadhaar, SSN, and API key/token patterns before any text enters the local planner or log.

## Build
```bash
gradle testDebugUnitTest assembleDebug --no-daemon
```
Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`.
