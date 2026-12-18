## Smooth v1.3.1 — "encoder produced no frames" fix, and a failure message you can act on

### What's new

- **Fixed the "encoder produced no frames" failure that survived v1.3.0's retry.** The retry only changed encoder *tuning*; the report came back identical, which pointed at the input path instead:
  - **Every decoded image is now fed to the encoder.** The loop used to require `BufferInfo.size > 0`, and some decoders report size 0 for perfectly valid output images — so every frame was silently dropped. The decoded `Image` is now the source of truth.
  - **The input colour format is negotiated with the codec** (`flexible → semi-planar → planar`) instead of assuming flexible YUV, and if the encoder refuses `getInputImage()` the app writes contiguous I420/NV12 bytes into the input buffer instead.
  - **The muxer starts from the first real sample** when a codec never sends `INFO_OUTPUT_FORMAT_CHANGED`, so those frames are no longer lost (the track is only added once codec config is present, so output stays playable).
  - A decoder that reaches end of stream without a usable image now fails with its own message, separate from encoder silence.
- **Conclusive error text.** If it still fails, History shows e.g. `encoder produced no frames [c2.qti.avc.encoder video/avc flexible 1280x720 @2000000bps fps=30 pass=0 fed=0 out=0 muxStarted=false flushTimedOut=false bytes=0]`. `fed=0` means nothing usable came out of the decoder; `fed>0, out=0` means the encoder took frames and stayed silent. Either way the next report is enough to pinpoint it.
- **Retry contract unchanged in spirit:** only the historic `encoder produced no frames` prefix triggers the single plain-CBR/Baseline fallback pass. Extractor, decoder and muxer failures fail fast and are recorded honestly.

### Also in this release

- Host test suite grew from 38 to **49 checks** — the pure encoder logic (colour-format preference, diagnostic formatting, retry predicate) moved into `EncoderDiagnostics.java` so it is testable without a device.
- Still **fully offline**: no INTERNET permission, framework APIs only, zero third-party dependencies.
- Release downloads still contain **only the APKs and `SHA256SUMS.txt`**; screenshots live in [`docs/SCREENSHOTS.md`](docs/SCREENSHOTS.md).

### Honest testing note

The headless guest image has no `media.extractor` service, so it fails before any encoder exists and cannot exercise this fix. The pure logic is host-tested (49/49); the `android.media` wiring is compile- and review-verified and labelled as such in [`TESTING.md`](TESTING.md). Real verification needs a phone — and with the new `fed=`/`out=` fields, one logcat line is now enough.

### Downloads

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real Android phones |
| `Smooth-android-x86_64.apk` | Emulators and headless test rigs |
| `SHA256SUMS.txt` | Checksums for both |

Requires Android 8.0+ (API 26). Test APKs are signed with the Android debug key so they install anywhere.
