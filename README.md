# Transcribe

Offline, real-time speech-to-text for Android, in Swedish and English. All
recognition runs on the phone, only text is saved, and no audio is ever stored.

<p>
  <img src="docs/screenshots/live.png" width="260" alt="Live view">
  <img src="docs/screenshots/history.png" width="260" alt="Session history (transcript previews blurred)">
  <img src="docs/screenshots/settings.png" width="260" alt="Settings">
</p>

## Why

I wanted perfect memory. Transcribe turns speech into text, fully offline, in
Swedish and English, with a timestamp on every line. I run it on an old Android
phone and give each day's transcripts to an LLM, which writes me a journal: what
I did and when, what I talked about doing, and what I still haven't followed up on.

It works just as well for meetings, lectures, interviews or anything else you
want in writing.

**Privacy by design:** all speech recognition runs on the device, no audio is
ever saved (only text), and nothing leaves the phone unless you move it yourself.

**Be considerate:** transcribing other people's speech can be subject to local
laws, so respect the people around you.

## Features

- Live transcription in a foreground service that keeps running with the screen off
- Automatic switching between Swedish and English
- Several engines: [Kroko](https://huggingface.co/Banafo/Kroko-ASR) streaming
  models (default, fastest), [whisper.cpp](https://github.com/ggml-org/whisper.cpp)
  for higher-quality or imported audio files, plus Omnilingual and Vosk fallbacks
- Thermal governor that backs off before the phone overheats
- Sessions rotate at midnight and are saved as timestamped `.srt` and `.json` in
  `Android/data/se.svahnen.transcribe/files/Documents/`, so they are easy to feed
  to other tools
- Searchable history, plus import of existing audio files
- Experimental anonymous speaker labels (Person 1–10), off by default

The interface is currently in Swedish.

## Building

Requirements: Android SDK (compileSdk 35), NDK `25.2.9519653`, CMake and JDK 17 or 21.

```sh
git clone --recursive https://github.com/Svahnen/transcribe.git
cd transcribe
echo "sdk.dir=/path/to/Android/Sdk" > local.properties   # or open the project in Android Studio
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The first build downloads the official
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 1.13.4 AAR into `app/libs/`
and verifies its checksum. whisper.cpp is pinned as a git submodule in `third_party/`.

## Models

Models are too large to ship in the repository or the APK, so you download them
once and copy them to the phone. The app looks for them in
`/sdcard/Android/data/se.svahnen.transcribe/files/models/`, which exists after
the app has been opened once.

### Kroko (default live mode)

Download the community packages from
[Banafo/Kroko-ASR](https://huggingface.co/Banafo/Kroko-ASR/tree/main), unpack them
and push them to the phone:

```sh
python3 tools/unpack_kroko.py Kroko-SV-Community-64-L-Streaming-001.data kroko/sv
python3 tools/unpack_kroko.py Kroko-EN-Community-64-L-Streaming-001.data kroko/en
adb push kroko/. /sdcard/Android/data/se.svahnen.transcribe/files/models/kroko/
```

Each language folder should contain `encoder.onnx`, `decoder.onnx`, `joiner.onnx`
and `tokens.txt`. The Kroko community models are licensed CC-BY-SA by Banafo.

### Whisper (quality modes and file import)

Download one or more ggml models from
[ggerganov/whisper.cpp](https://huggingface.co/ggerganov/whisper.cpp/tree/main)
and push them directly into `models/`:

```sh
adb push ggml-base-q8_0.bin /sdcard/Android/data/se.svahnen.transcribe/files/models/
```

`ggml-base-q8_0.bin` suits all-day use on older phones, `ggml-small-q5_1.bin`
gives better quality for imported files, and `ggml-tiny-q5_1.bin` is the fastest.

## Status

This is a personal project that I use every day on a OnePlus 7T Pro. It works
well for me but is not polished for general use yet. In particular, models have
to be installed by hand.

## License

Copyright 2026 Jonny Svahn ([Svahnen](https://github.com/Svahnen)).

Licensed under the [Apache License 2.0](LICENSE). If you redistribute this project
or build on it, keep the [NOTICE](NOTICE) file with its attribution.
`whisperlib/` is adapted from whisper.cpp and remains under its
[MIT license](whisperlib/LICENSE).
