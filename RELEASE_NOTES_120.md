## Smooth v1.2.0 — audio fixed, HEVC, auto-watch

### What's new

- **Non-AAC audio is re-encoded, never dropped** — Opus/PCM/AC3/etc. are decoded and re-encoded to AAC (128 kbps stereo), then packet-remuxed with the video. AAC sources still copy losslessly. If re-encoding ever fails, the job falls back to video-only and says so in History.
- **HEVC output (Auto/H.264/HEVC setting)** — Auto picks HEVC only when a *hardware* HEVC encoder exists (`EncoderCapabilities` + `isHardwareAccelerated`), with automatic fallback to H.264. Balanced/resolution presets prefer variable-bitrate with the planned bitrate as a ceiling when supported; % and target-MB stay strictly bitrate-controlled.
- **Background auto-watch** — a framework `JobScheduler` job triggered by new media in the Videos collection (no new dependencies). It rescans your filesystem folders and either notifies "n large videos waiting" or, with the new **Auto-shrink new finds** toggle, queues them for compression (charging rules still apply). Re-armed on every launch.
- **Polish** — Home sort chips (Size/Newest/Name), a History action on completion notifications, F-Droid/fastlane metadata in `fastlane/`, and optional real upload-key signing via `keystore.properties` (see `keystore.properties.example`; CI still builds debug-signed).

### Files

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real phones |
| `Smooth-android-x86_64.apk` | Emulators / headless rigs |

Checksums in `SHA256SUMS.txt`. Android 8.0+ (API 26). No INTERNET permission.

### Verification

Host engine 32/32 · host encoder experiment (CRF vs bitrate vs HEVC, SSIM-measured on a synthetic fixture — numbers + caveats in `TESTING.md`) · headless guest: sort reordering proven, watch-job scheduling bug (`addTriggerContentUri` + persisted) found and fixed in-guest, Settings rendered. Audio re-encode and HEVC encode quality/speed need real hardware.
