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
  `Documents/Transcribe` (single copy via MediaStore), so they are easy to feed
  to other tools
- History: a lazy, scalable list; opening a session scrolls to its first line;
  all stamps are shown in local time; lines can be edited, deleted or
  multi-selected; import of existing audio files
- Search (see below)
- Experimental anonymous speaker labels (Person 1–10), off by default

The interface is currently in Swedish.

## Search

- **History list:** the query filters and ranks sessions. Scores: exact date
  1000, month/weekday prefix 600, partial date 400 (so "19" matches the 19th),
  whole-word text match 500 + 5 per hit, substring text match 100 + 1 per hit,
  clock time 300 (exact) / 150 (partial). A bare number such as "14" is tried as
  text first, then as an hour.
- **Inside a session:** search by text or by clock time, step with prev/next, and
  tap a result to jump to the match.
- Editing or deleting lines of the session that is currently recording goes
  through `TranscriptionService.editLive`, so the running service and the files
  stay consistent.

## Storage

Sessions are stored once, via MediaStore in `Documents/Transcribe`. On first
start after the update, existing files in the app directory are migrated
one time. Writes are crash-safe: data goes to a staged file first and is then
moved into place.

**Always update with `adb install -r`. Never uninstall first:** the app would
lose MediaStore ownership of its files in `Documents/Transcribe`.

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
and verifies its checksum. A JDK 17 or 21 is required (newer JDKs fail); point
`JAVA_HOME` at it, e.g. `export JAVA_HOME=/usr/lib/jvm/java-21-openjdk`. whisper.cpp is pinned as a git submodule in `third_party/`.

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

## Changelog

- 0.10.65 (158): tapping the "Transcribe lyssnar" notification opens the app.
- 0.10.64 (157): battery. The Kroko engine decodes Swedish first and runs the
  English model only when the Swedish text is non-empty and looks English
  or uncertain (mean log-prob < -0.5, or >= 2 English stopwords with < 3
  Swedish markers); English then wins only with the old margin rule and at
  least 85% of the Swedish word count. About 38% fewer decodes in the offline
  benchmark, same or better WER (code-switching 36% -> 17%). Logcat tag
  KrokoGate shows en_decoded.
- 0.10.63 (156): recording resumes after an app update or reboot. If it was
  running (and not stopped by the user), a receiver restarts the microphone
  service; when Android refuses that from the background, a high-priority
  notification "Inspelningen stoppades - tryck för att fortsätta" restarts it
  with one tap.
- 0.10.62 (155): confidence gate against junk words. A chunk whose mean token
  log-prob is below -1.0 (below -0.6 if it has fewer than 8 words) is dropped,
  and inside a kept chunk words with mean token log-prob below -1.2 are cut.
  Quiet or unintelligible audio now gives either similar words or nothing
  instead of random (often English) words. Offline on the voice test at 7
  volume levels: normal volume unchanged, 99% of the words from unintelligible
  speech removed. Dropped text is logged under the tag KrokoGate.
- 0.10.61 (154): back to the 0.10.58 chunking (1.8 s hangover, 12 s limit).
  The pause cutting in 0.10.59/0.10.60 did not hold up live: offline it gave
  5-7 s chunks at every volume, but on the phone it over-cut (median 3.3-4 s,
  cuts inside phrases) and scored worse than fixed chunks at the volumes
  tested. Pause cutting needs to work at every volume before it comes back.
  The 0.10.58 language choice is kept.
- 0.10.60 (153): the pause level is now relative, so pause cutting works at
  every volume. It is 3 % of the recent speech peak (-30 dB) and never below
  2.5x the noise floor. 0.10.59 capped it at 2.5x the floor, which only fitted
  far-field speech: close loud speech (rms 300-1200, floor ~4) never went below
  that level between phrases, so chunks were all cut at the 12 s limit in the
  middle of sentences, and the first or last seconds of such chunks were lost
  by the recogniser (whole phrases missing). Offline, chunk lengths are now the
  same from speech rms 30 to 4000 (median 5.4 s).
- 0.10.59 (152): live audio is cut at speech pauses instead of the fixed 12 s
  limit. A chunk ends after 600 ms below a pause level of at most 2.5x the tracked
  noise floor (minimum 2.5 s) and the next chunk starts at once with the last
  600 ms, so quiet first words are kept; at the limit it is cut at the quietest
  300 ms of the last 3 s. Short quiet chunks with 3+ strong blocks and peak
  1.5x the start gate are no longer discarded as weak. Previously only a 1.8 s hangover ended a
  chunk, longer than the pauses between phrases, so every chunk ran 11.2 s and
  language switches and words fell on chunk edges.
- 0.10.58 (151): Kroko language choice is now stateless per chunk: Swedish by
  default, English only when the English model's mean token log-prob is within
  0.3 of the Swedish model's (plus a Swedish marker-word veto). The old sticky
  marker-word switch got stuck in English after TV speech.
- 0.10.57 (150): filter truncated "(... tyst under denna insp" hallucination cues
  (prefix-tolerant, bracket-led only; applied centrally in appendAt and live text). Whisper: suppress_nst + explicit
  no_speech_thold; Kroko: annotation confidences logged (KrokoAnnotation).
- 0.10.56 (149): search in history list and inside sessions (ranked, date and
  clock-time aware, prev/next, jump to match).
- 0.10.55 (148): single-copy storage via MediaStore with one-time migration and
  crash-safe staged writes.
- 0.10.54 (147): history overhaul: lazy list, local-time stamps, scroll to first
  line, per-line edit/delete/multi-select.

## License

Copyright 2026 Jonny Svahn ([Svahnen](https://github.com/Svahnen)).

Licensed under the [Apache License 2.0](LICENSE). If you redistribute this project
or build on it, keep the [NOTICE](NOTICE) file with its attribution.
`whisperlib/` is adapted from whisper.cpp and remains under its
[MIT license](whisperlib/LICENSE).
