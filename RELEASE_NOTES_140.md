## Smooth v1.4.0 — the encoder fix that changes the input path, an internal log viewer, batch cancel, and full preset control

### The "encoder produced no frames" fix

v1.3.1's failure lines finally said where to look: `fed=817 … out=0 muxStarted=true` on **both** H.264 and HEVC — the encoder accepted hundreds of frames and never emitted a single sample, with the flexible-YUV Image input. Retuning the encoder (v1.3.0's plain-CBR retry) couldn't fix that, so v1.4.0 changes the input path:

- **An encoder attempt ladder.** Each compression tries, in order: flexible-Image input → semi-planar (NV12) byte-buffer input → planar (I420) byte-buffer input → plain-CBR variants of the first two, on the requested codec (HEVC falls back to H.264 last). The first configuration that actually produces frames wins.
- **Early abort.** A configuration that has swallowed 300 fed frames without emitting anything is abandoned immediately instead of decoding the whole file into a dead encoder — falling back now costs seconds.
- **Monotonic timestamps.** Frame timestamps are forced strictly increasing before they reach the encoder, so VFR/screen-recording sources with repeated or rewound pts can't silently drop every frame.
- **Honest, complete diagnostics.** Failure text now includes the attempt label, every encoder output buffer (`encOut=`/`encBytes=`), and is no longer truncated at 160 characters, so History shows the whole story.

### New: internal logcat

A **Logs** tab (also under Settings → About) shows Smooth's own log lines — encoder attempts, advertised colour formats, fed/out counters, batch start/finish, failures — with **Refresh / Copy / Share / Clear**. The log is kept on the phone (`smooth-log.txt`) and survives restarts. When something fails, this screen is the first place to look, and Copy/Share sends exactly what's needed to diagnose it.

### Batch cancel for waiting videos

- **Select** button on Home (no more long-press hunting): select several videos and **Compress**, **Cancel shrink**, or **All**, in one batch.
- **Cancel all waiting** clears the whole queue at once (with confirmation).
- Per-video **✕** on each waiting row, and **Cancel shrink** in the video detail.
- Cancelling removes videos from the waiting list (marked skipped; bring any back anytime from History). Files on disk are never touched.
- The running-job button is now **Cancel batch**, and starting a second batch while one runs is refused with an explanation instead of silently dropping the queue.

### Custom presets: your size, your CRF, your factors

The preset editor now lets you type your own size and quality:

- **Custom size field:** `720p` = height 720 with width auto-calculated from the aspect ratio · `854w` = width 854 · `480h` · `1280` = longest side at most 1280 · `854x480` = exact size. Height/width/longest never upscale.
- **Quality mode:** Auto (bitrate), **CBR**, **VBR**, or **CQ with your own CRF (0–51, lower = better)** — mapped onto the encoder's constant-quality range.
- **Exact bitrate** (kbps) and **exact fps** fields next to the dropdowns.
- **Keyframe interval** (GOP: auto/1s/2s/5s/10s) and **audio bitrate** (forces an audio re-encode at that bitrate instead of copying AAC).

Existing presets keep working unchanged — every new field defaults to auto.

### Also in this release

- Host test suite grew from 49 to **70 checks**, covering the attempt ladder, CRF mapping, dimension parsing/planning, the log ring buffer, and long-error ledger round-trips.
- Settings “About” now shows the right version again.
- Still **fully offline**: no INTERNET permission, framework APIs only, zero third-party dependencies.
- Release downloads still contain **only the APKs and `SHA256SUMS.txt`**; screenshots live in [`docs/SCREENSHOTS.md`](docs/SCREENSHOTS.md).

### Honest testing note

The headless guest still has no `media.extractor` service, so it cannot exercise a real encode; it was used as a launch/UI regression check (Logs tab, batch-cancel controls, preset editor render). The pure encoder logic is host-tested (70/70); the `android.media` wiring is compile- and review-verified. If a compression still fails on your phone, open **Logs → Copy** and send that text with your phone model — it now contains the attempt sequence that decides the answer.

### Downloads

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real Android phones |
| `Smooth-android-x86_64.apk` | Emulators and headless test rigs |
| `SHA256SUMS.txt` | Checksums for both |

Requires Android 8.0+ (API 26). Test APKs are signed with the Android debug key so they install anywhere.
