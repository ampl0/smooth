# Smooth — background video shrinker for Android

**Find the big videos in your folders and shrink them in place. No account, no uploads, no internet.**

<p align="center">
  <img src="docs/promo/promo-1-home.jpg" width="300" alt="Smooth home — total saved, Scan now and Shrink all, videos waiting to shrink">
  <img src="docs/promo/promo-2-plan.jpg" width="300" alt="Probe and plan before you shrink — duration, dimensions, bitrate, estimated result">
  <img src="docs/promo/promo-3-folders.jpg" width="300" alt="Watch the folders that fill up — Download, Movies, or any folder via the system picker">
</p>

<p align="center"><em>Big downloads, half the size · Know before you shrink · Watch the folders that fill up</em></p>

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

Checksums are in the release's `SHA256SUMS.txt`. Install the APK, open
**Smooth**, and let the first scan find the bundled demo clip:

1. **Add folders** (Folders tab) — presets like **Download**/**Movies**, or
   any folder with the system picker (the picker also covers SD cards).
2. **Scan now** — large videos appear under *Waiting to shrink* with a
   probe (size · duration · dimensions) and an estimated result.
3. **Tap one** for the full plan, or **Shrink all** to run the queue.
4. **History** remembers every compression, failure, skip — and every file
   you delete from there stays as a tombstone entry.

### Good to know

- Works **fully offline** — the app has no INTERNET permission at all.
- **Background jobs** run as a foreground service with live progress and a
  completion notification; you can leave the app mid-compression. Jobs
  refuse to start without enough free space for the output, and pause
  briefly if the phone reports severe thermal throttling.
- **Real thumbnails** on every waiting row (cached frames; gradient
  fallback), and **per-folder modes**: tap a folder's Mode chip to give
  just that folder its own shrink preset.
- **Compress with Smooth** from any app: send it a video and it lands in the
  watch folder, ready to shrink.
- Shrink presets: **Balanced** (≤1280px, ~40% smaller), **Smaller**
  (≤854px, ~65% smaller), explicit **480p / 720p / 1080p** caps,
  **percentage of original**, **target MB**, or **Near-lossless**
  (original resolution, constant-quality encode when the device encoder
  supports it). AAC audio is copied through untouched.
- **Jobs your way**: long-press waiting rows to multi-select (Compress /
  Skip selected), or hit **Compress all here** on any folder card. Each
  folder can carry its own mode override.
- **Battery & heat respectful**: optional Gentle mode (lowest encoder
  complexity, earlier thermal pause, stops under 15% battery unplugged),
  pause-when-hot, only-while-charging, and a frame-rate cap (24/30/60) —
  jobs are sequential and frame-by-frame, never whole-file in RAM.
- Requires Android 8.0+ (API 26). Test APKs are signed with the Android
  debug key so they install anywhere; use your own upload key for a store.
- Audio: AAC is copied losslessly; other codecs (Opus, PCM, AC3…) are
  re-encoded to AAC instead of being dropped (v1.2.0). Output codec is
  Auto/H.264/HEVC — Auto picks HEVC only with a hardware encoder.
  Rotation metadata is preserved as an orientation hint in the output.

## Build from source

Requirements: JDK 17, Android SDK 34 (`platforms;android-34`,
`build-tools;34.0.0`).

```bash
./gradlew assembleRelease   # per-ABI APKs in app/build/outputs/apk/release/
bash tools/make_fixtures.sh # host-test fixtures (ffmpeg)
javac -d /tmp/sc app/src/main/java/app/smooth/{VideoProbe,ScanEngine,Ledger,CompressPlanner,FolderEntry}.java tools/host-test/TestMain.java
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
  nearest-neighbour YUV420 scale → H.264 encode → MediaMuxer, with AAC
  samples pumped through a second extractor so audio/video timestamps
  interleave correctly. Sequential feed/drain — the pipeline shape proven
  in the headless guest spike (see `docs/IDEA-AND-PROCESS.md`).
- **`CompressService`** — foreground service (`dataSync`) with throttled
  progress notifications; every notification call is guarded so a
  binder-less environment can never kill a job.
- **`Ledger`** — the permanent record, one escaped tab-separated line per
  event in `files/ledger.txt`. Scans suppress anything the ledger already
  knows (path+size), so compressed outputs and skipped files don't
  resurface; deleting a history file leaves a `DELETED` tombstone.
- **Folders** come in two kinds: filesystem presets (need media/all-files
  permission on some Android versions) and SAF trees from the system
  picker (no permission needed, SD cards included), handled through
  `DocumentsContract` directly.

## Testing

Layered, cheapest first — full details, numbers and evidence in
[`TESTING.md`](TESTING.md) and [`test-evidence/`](test-evidence/):

1. **Host engine** — 29 JVM checks: MP4 probe vs ffmpeg fixtures (incl.
   moov-at-end files and a byte-patched 90° rotation), scan/filter rules,
   ledger escaping/tombstones, planner math for all four modes.
2. **Static** — PenguDroid-FastTest `pengux triage` (~6–18 ms): 41 classes
   after R8, no INTERNET permission, one activity, one service, one provider.
3. **Headless UI (PenguDroid)** — real launch of the shipped release APK:
   first-run seeding, auto-scan finding the demo via the pure-Java probe,
   candidate detail dialog, all four tabs via label taps, and a tap-driven
   compress that runs the foreground service end-to-end and records its
   (guest-only) extractor failure in History.
4. **Real device** — actual transcode quality/speed and SAF write-back:
   *not* claimed (headless testing can't prove them; the guest has no
   `media.extractor` service — see Testing).

Headless method: [`ampl0/pengudroid-fasttest`](https://github.com/ampl0/pengudroid-fasttest)
(`pengux` CLI/MCP, ~8 s to first frame, no KVM/GPU/device).

## Documentation

- [`docs/PROJECT-JOURNEY.md`](docs/PROJECT-JOURNEY.md) — the whole story in
  one file: original ask → spike lessons → v1.0 build → layered testing →
  publishing.
- [`docs/IDEA-AND-PROCESS.md`](docs/IDEA-AND-PROCESS.md) — the idea, the
  research findings, architecture decisions, UI design system, and every
  hurdle hit (guest extractor/encoder limits, tkhd parsing, SAF).
- [`docs/AI-REPRODUCE-GUIDE.md`](docs/AI-REPRODUCE-GUIDE.md) — a complete,
  step-by-step reproduction for the next agent/human: SDK, build, host
  tests, fixtures, and the exact headless guest ladder used here.
- [`TESTING.md`](TESTING.md) — measured results per rung, with evidence.

## License

Apache-2.0 — see [`LICENSE`](LICENSE). Built with the same pure-Java,
no-AndroidX, test-cheapest-first approach as
[`CleanVoice`](https://github.com/ampl0/cleanvoice).
