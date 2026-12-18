## Smooth v1.1.0 — folder jobs, resolution presets, battery/heat respect

### What's new

- **Select tasks, run jobs by folder** — long-press any waiting row to enter multi-select (Compress / Skip selected, with highlight + Done), and every folder card gets a **Compress all here** action. Each folder can keep its own shrink-mode override (Mode chip on the Folders tab).
- **Explicit resolution presets** — 480p (854px), 720p (1280px), 1080p (1920px) longest-side caps alongside Balanced/Smaller, percentage-of-original and target-MB.
- **Near-lossless preset** — original resolution at max quality. Uses constant-quality (CQ) encoding when the device encoder supports it (`EncoderCapabilities`), falls back to a high-bitrate encode otherwise. Honestly labelled: hardware encoders can't guarantee mathematically lossless, so output may be similar in size to the original.
- **Battery & heat respectful** —
  - *Gentle mode*: lowest encoder complexity, earlier thermal pause, stops under 15% battery when unplugged (videos stay queued).
  - *Pause when hot*: pauses jobs under severe thermal throttling.
  - *Frame-rate cap*: Original / 24 / 30 / 60 fps — big saver on 60fps screen recordings.
  - Jobs always run one file at a time, frame-by-frame (never whole-file in RAM), with the v1.0.1 low-storage guard still in front.
- Plus the v1.0.1 UI polish: thumbnails, duration badges, tab count badges, History Open/Share.

### Files

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real phones |
| `Smooth-android-x86_64.apk` | Emulators / headless rigs |

Checksums in `SHA256SUMS.txt`. Debug-signed test builds — use your own upload key for a store. Android 8.0+ (API 26). No INTERNET permission.

### Verification

Host engine 32/32 (new preset math included) · static triage clean · headless guest: multi-select long-press, per-folder mode tap-cycle (Global→480p) proven downstream in the service's ledger plan (`540p · 1.2 Mbps · ~1.3 MB`), Settings presets rendered. CQ/thermal/battery effects need real hardware — see `TESTING.md`.
