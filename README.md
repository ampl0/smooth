<p align="center">
  <img src="docs/promo/logo.png" width="180" alt="Smooth logo">
</p>

<h1 align="center">Smooth — background video shrinker for Android</h1>

<p align="center"><strong>Find the big videos in your folders and shrink them in place. No account, no uploads, no internet.</strong></p>

<p align="center">
  <a href="https://github.com/ampl0/smooth/releases/latest">Download</a> ·
  <a href="docs/SCREENSHOTS.md">Screenshots</a> ·
  <a href="TESTING.md">Testing</a> ·
  <a href="docs/PROJECT-JOURNEY.md">How it was built</a>
</p>

Smooth watches the folders where your storage goes — Instagram downloads,
camera exports, screen recordings — spots the videos over a size you choose,
and compresses them **in the background** with Android's built-in MediaCodec.
By default the shrunk file **replaces** the original in place; if you prefer,
it keeps the original and writes a `_smooth` copy instead. Everything Smooth
does — including the files you later delete — is remembered in a permanent
History ledger, so nothing is ever silently forgotten.

## Download

From the [latest release](https://github.com/ampl0/smooth/releases/latest):

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real Android phones (most devices today) |
| `Smooth-android-x86_64.apk` | Emulators and headless test rigs |
| `SHA256SUMS.txt` | Checksums for both |

Releases contain **only the APKs and checksums** — screenshots live in
[`docs/SCREENSHOTS.md`](docs/SCREENSHOTS.md) so they stay in the repo and
never bloat a download.

Install the APK, open **Smooth**, and let the first scan find the bundled
demo clip:

1. **Add folders** (Folders tab) — presets like **Download**/**Movies**, or
   any folder with the system picker (the picker also covers SD cards).
2. **Scan now** — large videos appear under *Waiting to shrink* with a
   probe (size · duration · dimensions) and an estimated result.
3. **Pick a mode per video** — every waiting row has its own **Mode**
   dropdown (Global, a built-in preset, or one of your named presets).
4. **Tap one** for the full plan, or **Shrink all** to run the queue.
5. **History** remembers every compression, failure, skip — and every file
   you delete from there stays as a tombstone entry.

## What's new in 1.5.0

- **Phone-care monitoring + guard, really implemented.** The Logs tab
  shows live battery %/charging, battery temperature, health/capacity,
  thermal state, Smooth's RAM and CPU time, and free phone RAM. During
  batches the phone is sampled every 15 s into the log (with battery
  drain + average CPU at batch end).
- **Guard battery & heat (Settings, on by default).** Compression
  *pauses mid-file* — never cancels — when the battery drops below your
  unplugged threshold (default 15%), reaches 42°C, or the phone is
  thermally throttling, then resumes by itself. Gentle mode pauses at
  moderate thermal instead of severe.
- **84 host checks.**

### Earlier: 1.4.1


- **Progress bar no longer runs twice per video.** It was driven by
  decoder timestamps on every encoder attempt, so a silently-failing
  first configuration filled the bar, restarted it, and the working
  configuration filled it again. Progress now only moves once the
  current encoder attempt is actually emitting frames, and the status
  line says which configuration is being tried.
- **Waiting queue de-duplicated.** Overlapping watched folders could
  queue the same file twice (compress it, then compress the output
  again). Candidates are now deduped by path+size.
- **Learns your device's working encoder config.** After a file proves
  which encoder input path works (e.g. NV12 after flexible fails),
  later files start there directly instead of re-trying dead paths.

### Earlier: 1.4.0


- **"encoder produced no frames" — fixed properly.** The v1.3.1 numbers
  (`fed=817, out=0` on both H.264 and HEVC) proved the flexible-Image
  input path itself was being swallowed by the encoder. 1.4.0 walks an
  attempt ladder — flexible-Image → NV12 byte-buffer → planar → plain-CBR
  variants — abandoning a silent path after 300 fed frames, forces
  monotonic timestamps, and stops truncating failure text in History.
- **Internal logcat.** A new **Logs** tab shows every encoder attempt and
  batch event, with copy/share/clear; the log is kept on-device.
- **Batch cancel.** **Select** several waiting videos to compress or cancel
  them together, **Cancel all waiting** to empty the queue, per-video ✕,
  and **Cancel batch** for a running job.
- **Your size, your CRF.** Presets accept typed dimensions — `720p`
  (height, width auto), `854w`, `480h`, `1280`, or exact `854x480` — plus a
  real **CRF 0–51**, CBR/VBR/CQ mode, exact bitrate/fps, keyframe interval
  and audio bitrate.
- **70 host checks** (was 49), covering the ladder, CRF mapping, dimension
  parsing and the log buffer.

### Earlier: 1.3.1

- **"encoder produced no frames" fix.** v1.3.0's retry only changed
  encoder tuning and the report came back identical, so 1.3.1 fixes the
  input path: every decoded `Image` is fed (no more `size > 0` gate), the
  encoder's input colour format is negotiated with the codec
  (flexible → semi-planar → planar) with an I420/NV12 byte-buffer
  fallback, and the muxer starts from the first real sample when
  `INFO_OUTPUT_FORMAT_CHANGED` never arrives.
- **Conclusive failure text.** History now records the encoder name/mime,
  colour format, dimensions, bitrate, fps, pass, frames fed, frames
  muxed, muxer state and output bytes, e.g.
  `encoder produced no frames [c2.qti.avc.encoder video/avc flexible
  1280x720 @2000000bps fps=30 pass=0 fed=0 out=0 muxStarted=false …]`.
- **49 host checks** (was 38): the pure encoder logic lives in
  `EncoderDiagnostics.java` so it is testable off-device.

### Earlier: 1.3.0

- **Named custom presets.** Settings → *Custom presets* → **New preset**:
  give it a name and choose a **resolution cap**, **video bitrate**,
  **codec** (Auto / H.264 / HEVC) and **frame rate** from dropdowns. The
  preset then shows up by name (`◆ Reels 720`) in every mode dropdown —
  use it globally, per folder, or for a single video.
- **Dropdowns instead of tap-to-cycle.** The per-video **Mode** row, the
  per-folder **Mode** row and the Settings codec/FPS rows are all real
  dropdown lists now — no more tapping through modes to reach the one you
  want.
- **More per folder.** Tap a folder row for its menu: **Compress all
  here**, **Rescan folder**, **Stop watching**. The Mode dropdown stays
  inline for one-tap changes.
- **History that lets you experiment.** *Re-shrink with current preset…*
  on any entry forgets it and offers the file again; *Forget & re-offer
  all (N) — test presets* resets every result at once so a new preset can
  be tried on the same queue (deleted tombstones are kept).
- **New launcher icon** (adaptive + legacy), matching the in-app logo.
- **Encoder "no frames" hardening.** The transcode loop now has a bounded
  decoder idle guard and a bounded 90 s flush, and retries exactly once
  with a plain CBR encoder config when an encoder reports no frames —
  instead of hanging at "processing" with no output.

## Good to know

- Works **fully offline** — the app has no INTERNET permission at all.
- **Background jobs** run as a foreground service with live progress and a
  completion notification; you can leave the app mid-compression. Jobs
  refuse to start without enough free space for the output, and pause
  briefly if the phone reports severe thermal throttling.
- **Real thumbnails** on every waiting row (cached frames; gradient
  fallback).
- **Compress with Smooth** from any app: send it a video and it lands in the
  watch folder, ready to shrink.
- **Built-in presets**: **Balanced** (≤1280px, ~40% smaller), **Smaller**
  (≤854px, ~65% smaller), explicit **480p / 720p / 1080p** caps,
  **percentage of original**, **target MB**, or **Near-lossless**
  (original resolution, constant-quality encode when the device encoder
  supports it). Plus any number of **named presets** of your own.
- **Jobs your way**: long-press waiting rows to multi-select (Compress /
  Skip selected), or hit **Compress all here** on any folder card. Mode
  priority is per-video → per-folder → global.
- **Battery & heat respectful**: optional Gentle mode (lowest encoder
  complexity, earlier thermal pause, stops under 15% battery unplugged),
  pause-when-hot, only-while-charging, and a frame-rate cap (24/30/60) —
  jobs are sequential and frame-by-frame, never whole-file in RAM.
- Requires Android 8.0+ (API 26). Test APKs are signed with the Android
  debug key so they install anywhere; use your own upload key for a store.
- Audio: AAC is copied losslessly; other codecs (Opus, PCM, AC3…) are
  re-encoded to AAC. Output codec is Auto/H.264/HEVC — Auto picks HEVC
  only with a hardware encoder. Rotation metadata is preserved as an
  orientation hint in the output.

## Build from source

Requirements: JDK 17, Android SDK 34 (`platforms;android-34`,
`build-tools;34.0.0`).

```bash
./gradlew assembleRelease   # per-ABI APKs in app/build/outputs/apk/release/
bash tools/make_fixtures.sh # host-test fixtures (ffmpeg)

javac -d /tmp/sc \
  app/src/main/java/app/smooth/{VideoProbe,ScanEngine,Ledger,CompressPlanner,CustomPreset,FolderEntry}.java \
  tools/host-test/TestMain.java
java -Dfixtures=$PWD/tools/host-test/fixtures -cp /tmp/sc app.smooth.TestMain
```

Pure Java + Android Views — **zero dependencies** (no AndroidX, no Compose):
MediaCodec/MediaMuxer for compression, framework `DocumentsContract` for
picked folders. Release builds are R8-minified with resources shrunk and
ship as per-ABI splits (arm64-v8a / x86_64).

The bundled demo clip (`app/src/main/assets/big-demo.mp4`, ~5.8 MB 720p) is
generated from ffmpeg's `testsrc2` pattern — no copyrighted content.

## How it works

- **`VideoProbe`** — a pure-Java MP4 box walker (mvhd/mdhd durations, tkhd
  dimensions + rotation matrix, stsd codecs). Streams with seeks, skips
  `mdat`, never loads a whole file. Host-verified against ffmpeg fixtures.
- **`Transcoder`** — MediaExtractor → MediaCodec decode to `Image` →
  nearest-neighbour YUV420 scale → H.264/HEVC encode → MediaMuxer, with AAC
  samples pumped through a second extractor so audio/video timestamps
  interleave correctly. Sequential feed/drain with bounded idle/flush
  guards and a single plain-CBR retry for encoders that refuse VBR/CQ.
- **`CompressService`** — foreground service (`dataSync`) with throttled
  progress notifications; every notification call is guarded so a
  binder-less environment can never kill a job.
- **`Ledger`** — the permanent record, one escaped tab-separated line per
  event in `files/ledger.txt`. Scans suppress anything the ledger already
  knows (path+size), so compressed outputs and skipped files don't
  resurface; deleting a history file leaves a `DELETED` tombstone, and
  *forget* keeps those tombstones intact.
- **`CustomPreset`** — the named-preset model (name, resolution cap, video
  bitrate, codec, FPS) stored as JSON in prefs and resolved through
  `SmoothPrefs.resolveOutputMime()` / `planForCandidate()`.
- **Folders** come in two kinds: filesystem presets (need media/all-files
  permission on some Android versions) and SAF trees from the system
  picker (no permission needed, SD cards included), handled through
  `DocumentsContract` directly.

## Testing

Layered, cheapest first — full details, numbers and evidence in
[`TESTING.md`](TESTING.md) and [`test-evidence/`](test-evidence/):

1. **Host engine** — 38 JVM checks: MP4 probe vs ffmpeg fixtures (incl.
   moov-at-end files and a byte-patched 90° rotation), scan/filter rules,
   ledger escaping/tombstones/forget, planner math for every mode, and the
   custom-preset label/bitrate/fallback paths.
2. **Static** — PenguDroid-FastTest `pengux triage` (~6–18 ms): no INTERNET
   permission, one activity, one service, one provider.
3. **Headless UI (PenguDroid)** — real launch of the shipped release APK:
   first-run seeding, auto-scan finding the demo via the pure-Java probe,
   candidate detail dialog, all four tabs, named presets in the per-video
   and per-folder dropdowns, the preset editor, the History batch forget +
   re-shrink flow, and a tap-driven compress that runs the foreground
   service end-to-end and records its (guest-only) extractor failure.
4. **Real device** — actual transcode quality/speed and SAF write-back:
   *not* claimed (headless testing can't prove them; the guest has no
   `media.extractor` service — see Testing).

Headless method: [`ampl0/pengudroid-fasttest`](https://github.com/ampl0/pengudroid-fasttest)
(`pengux` CLI/MCP, ~8 s to first frame, no KVM/GPU/device).

## Documentation

- [`docs/SCREENSHOTS.md`](docs/SCREENSHOTS.md) — every screenshot, per
  version, with what each one proves.
- [`docs/PROJECT-JOURNEY.md`](docs/PROJECT-JOURNEY.md) — the whole story in
  one file: original ask → spike lessons → v1.0 build → layered testing →
  publishing → the 1.3.0 preset work.
- [`docs/IDEA-AND-PROCESS.md`](docs/IDEA-AND-PROCESS.md) — the idea, the
  research findings, architecture decisions, UI design system, and every
  hurdle hit (guest extractor/encoder limits, tkhd parsing, SAF, dropdown
  dialogs in a headless guest).
- [`docs/AI-REPRODUCE-GUIDE.md`](docs/AI-REPRODUCE-GUIDE.md) — a complete,
  step-by-step reproduction for the next agent/human: SDK, build, host
  tests, fixtures, and the exact headless guest ladder used here.
- [`TESTING.md`](TESTING.md) — measured results per rung, with evidence.

## License

Apache-2.0 — see [`LICENSE`](LICENSE). Built with the same pure-Java,
no-AndroidX, test-cheapest-first approach as
[`CleanVoice`](https://github.com/ampl0/cleanvoice).
