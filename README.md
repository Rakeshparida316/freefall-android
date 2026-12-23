# Freefall for Android

An Android phone port inspired by [walidboulanouar/freefall](https://github.com/walidboulanouar/freefall) (MIT license) supporting **both**:

1. **Standalone On-Phone Mode** — works right on the phone with no PC required:
   - **Demo (Offline)**: scripted dry-run using the real Android UI tree, zero network/API key.
   - **Google Gemini**, **OpenAI**, and **OpenRouter** direct HTTPS API calls (API keys encrypted via Android Keystore / `EncryptedSharedPreferences`).
2. **Freefall Brain WebSocket Client (v1)** — speaks Freefall's exact `protocol/freefall-protocol.v1.json` contract (`ws://<host>:8765/v1/session`), including:
   - JSON envelopes (`session.create`, `input.text.append`, `computer.commands`, `computer.command.results`, `confirm.request`, `confirm.reply`, `ax.elements`, `ax.query`/`ax.result`, `ink.draw`, `say`, `task.updated`, `computer.input.nack`).
   - Binary media frames with the 13-byte big-endian `>BdI` header (`screen_frame` JPEG, `audio_in` PCM16 24 kHz mono, `voice_out` PCM16 24 kHz mono).

## Android capabilities
- **`FreefallAccessibilityService`**: extracts visible UI nodes into `#1..#N` (`isPassword` fields are always redacted), executes `press #N`, `type #N`, `focus #N`, taps, swipes, `back`/`home`/`recents`/`notifications`, and `open "App"`.
- **`ScreenCaptureService`**: foreground `MediaProjection` service capturing downscaled JPEG frames (440–1720 px max width).
- **`VoiceController`**: `SpeechRecognizer` + `TextToSpeech` for Standalone mode; 24 kHz PCM16 `AudioRecord`/`AudioTrack` for Brain WS mode.
- **`OverlayHudService`**: draggable floating pill (tap to talk, `STOP` emergency halt) + click-through `ink.draw` highlight overlay.

## Safety modes
- **Dry-run** (default): plans and highlights without posting input.
- **Guide**: explains and highlights only; refuses all input-posting commands.
- **Background**: allows only Accessibility element actions (`#N`), `open`, and system navigation.
- **Drive**: full tap/swipe/type control; requires explicit consent and still asks before sensitive actions (delete, pay, send, etc.).

## Build
```bash
gradle testDebugUnitTest assembleDebug
```
Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`.
