# Heart TTS for Android

An offline, on-device text-to-speech engine for Android. It runs a quantized ONNX neural voice model locally, registers as a system TTS engine so any app can use it, and can optionally expose an OpenAI-style HTTP API on localhost.

- **Fully offline:** no network or API key needed for synthesis.
- **System TTS engine:** select it in Android's text-to-speech settings and every app that uses Android TTS can speak with it.
- **Word timing:** the system engine reports word ranges through Android's standard `rangeStart` callback (derived from the model's predicted durations). Whether text is actually highlighted depends on the app using the engine.
- **Local HTTP server (optional):** `POST /v1/audio/speech` on `127.0.0.1:5000`, compatible with OpenAI-style TTS clients (WAV output).
- **Hardware acceleration:** tries NNAPI first and falls back to CPU automatically.
- **Built-in thread benchmark** to pick the fastest CPU thread count for your device.

## Language and voice

| | |
|---|---|
| Language | English (US) only (`eng-USA`) |
| Voice | Heart (`af_heart`) |
| Output | 24 kHz, 16-bit PCM, mono |

## How it works

```
text ──► Phonemizer ──► token ids ──► ONNX model (model_int8.onnx) ──► 24 kHz audio
          │                                  │
          │                                  └─► per-token durations ──► word boundaries
          ├─ dictionaries (us_gold.json, us_silver.json)
          ├─ suffix rules (-s, -ed, -ing), compounds, number expansion
          └─ eSpeak NG fallback for unknown words (via JNA)
```

1. **Phonemizer** (`Phonemizer.kt`) is a dictionary-based port of the core of [misaki](https://github.com/hexgrad/misaki) for US English. It looks words up in gold and silver dictionaries, handles common suffixes and compound words, spells out numbers and years, and splits long text into chunks at sentence boundaries (and at commas once a chunk gets long).
2. **Espeak** (`Espeak.kt`) is the fallback for words the dictionaries don't know. It calls eSpeak NG through JNA and maps its IPA output to the model's phoneme set.
3. **Engine** (`Engine.kt`) loads `model_int8.onnx` with ONNX Runtime, using NNAPI when available and the CPU otherwise. It takes `input_ids` and `speed`, and returns a `waveform` plus optional durations.
4. **HeartTtsService** (`HeartTtsService.kt`) is the Android `TextToSpeechService`. It streams audio to the calling app chunk by chunk and calls `rangeStart` for word highlighting. Android's speech rate maps to model speed (`rate / 100`, clamped to 0.5–3.0).
5. **ServerService** (`ServerService.kt`) is the optional foreground service that runs the local HTTP API.
6. **MainActivity** (`MainActivity.kt`) is a small control screen: open TTS settings, run the thread benchmark, start or stop the server, and copy the endpoint and a sample JSON request. It also contains the `CheckVoiceData` and `SampleText` activities Android's settings screen requires.

## Setup

> The model, dictionaries, native eSpeak library and Gradle setup are not part of the Kotlin sources, so fill in the details for your repo where marked.

### Required assets

| File | Location | Purpose |
|---|---|---|
| `model_int8.onnx` | `app/src/main/assets/` | Quantized voice model |
| `us_gold.json`, `us_silver.json` | `app/src/main/assets/` | Pronunciation dictionaries |
| `vocab.json` | `app/src/main/assets/` | Phoneme → token id map |
| `espeakdata.zip` | `app/src/main/res/raw/` | eSpeak NG data, unpacked to app storage on first launch |
| `libttsespeak.so` | `app/src/main/jniLibs/<abi>/` | eSpeak NG native library |

Dependencies: [ONNX Runtime for Android](https://onnxruntime.ai/docs/get-started/with-android.html) (`com.microsoft.onnxruntime:onnxruntime-android`) and [JNA](https://github.com/java-native-access/jna) (`net.java.dev.jna:jna`, AAR).

### Build

```bash
git clone https://github.com/Dave1475/HeartTTS_For_Android.git
cd HeartTTS_For_Android
./gradlew assembleDebug
```

Open the project in Android Studio and run it on a device, or install the APK from `app/build/outputs/apk/debug/`.

*TODO: add minimum Android version and where to get the model/assets.*

### Enable as your TTS engine

1. Open the app and tap **Open TTS settings** (or go to Settings → System → Languages & input → Text-to-speech output).
2. Choose **Heart TTS** as the preferred engine.
3. Use the settings screen's play button to hear the sample.

### Tune performance

Tap **Benchmark threads** in the app. It times synthesis with 1, 2, 4 and 6 threads, then saves the fastest setting (default is 2). The setting applies to the next synthesis.

## Local HTTP API

Tap **Start server** in the app. This starts a foreground service listening on `http://127.0.0.1:5000`. It is bound to the loopback interface only, so it is not reachable from other devices. On Android 13+ the app asks for notification permission, since the foreground service shows a notification.

### Endpoints

| Method | Path | Description |
|---|---|---|
| `POST` | `/v1/audio/speech` | Synthesize speech, returns `audio/wav` |
| `GET` | `/v1/models` | Lists the `heart-tts` model |
| `GET` | `/health` | Status, sample rate, and whether the model provides durations |

CORS headers are included, so browser-based tools can call the server.

### Example

```bash
curl http://127.0.0.1:5000/v1/audio/speech \
  -H "Content-Type: application/json" \
  -d '{"model": "heart-tts", "input": "Hello from my phone.", "response_format": "wav"}' \
  --output hello.wav
```

### Request parameters

| Field | Default | Notes |
|---|---|---|
| `input` (or `text`) | required | Text to speak |
| `response_format` | `wav` | Only `wav` is supported |
| `speed` | `1.0` | 0.5–3.0. If omitted, `length_scale` is used instead as `1 / length_scale` (default `length_scale` is 0.8) |
| `return_word_boundaries` (or `boundaries`) | `false` | Optional, **non-standard**: appends a custom data trailer to the WAV, see below. Leave off unless your client parses it |
| `model`, `voice` | ignored | Accepted for OpenAI-client compatibility; there is one model and one voice |

Parameters can also be passed in the query string; the JSON body takes precedence. Request bodies are limited to 1 MB, and synthesis requests are processed one at a time.

### Word boundaries (custom, non-standard)

Word timing over HTTP is a **custom extension, not an established format**. Nothing in the OpenAI API or in standard audio tooling understands it. It is off by default, and it only helps if the client you use was written to decode it. Standard OpenAI-compatible clients and audio players should leave it off.

With boundaries off (the default), the response is a plain WAV file.

With `"return_word_boundaries": true`, the response is no longer a plain WAV file: the WAV is followed by extra bytes laid out like this:

```
<WAV bytes>
<one line per word: "<start seconds> <word> <character index>">\n ...
WORD BOUNDARY DATA WITH INDEX\n
<4-byte big-endian length of the WAV section>
SIZE
```

A client has to do the decoding itself: read the last 4 bytes (`SIZE`) to detect the trailer, read the 4 bytes before that as the WAV length, then split the rest into the WAV section and the boundary text. A player that doesn't know about the trailer may ignore the extra bytes, or may fail or misbehave, so don't rely on either. Word starts are approximate, estimated from the model's per-token durations.

### Errors

Errors use the OpenAI error envelope:

```json
{ "error": { "message": "...", "type": "invalid_request_error", "param": null, "code": 400 } }
```

## Project structure

```
app/src/main/java/com/mykokorobuild/hearttts/
├── Engine.kt          ONNX Runtime session, NNAPI/CPU, inference
├── Phonemizer.kt      Text → phonemes → token ids, chunking, numbers
├── Espeak.kt          eSpeak NG fallback via JNA
├── HeartTtsService.kt Android TextToSpeechService
├── ServerService.kt   Optional local HTTP server
└── MainActivity.kt    Control screen + settings helper activities
```

## Limitations

- US English only.
- One voice (Heart).
- The HTTP server supports WAV output only.
- Words found in neither dictionary go through eSpeak NG, so their pronunciation may be less natural.

## Credits

- Voice model: [MithrilMan/teacher-in-the-loop](https://huggingface.co/MithrilMan/teacher-in-the-loop) by MithrilMan on Hugging Face.
- [misaki](https://github.com/hexgrad/misaki): the phonemization approach this port is based on.
- [eSpeak NG](https://github.com/espeak-ng/espeak-ng): fallback pronunciation.
- [ONNX Runtime](https://onnxruntime.ai/) and [JNA](https://github.com/java-native-access/jna).

## License

This project is licensed under the **GNU General Public License v3.0** (GPL-3.0). See [`LICENSE`](LICENSE) for the full text.

This license is required by [eSpeak NG](https://github.com/espeak-ng/espeak-ng), which is GPL-licensed and bundled with the app. Because the app links against it, the combined work has to be distributed under the GPL as well. Other bundled components (the voice model, ONNX Runtime, JNA, the dictionaries) keep their own licenses.
