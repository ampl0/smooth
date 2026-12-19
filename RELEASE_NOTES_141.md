## Smooth v1.4.1 — the progress bar no longer runs twice per video

### What was happening

Progress was reported from the **decoder's** timestamps on every encoder attempt. On phones where the first encoder configuration (flexible-Image input) silently produces no frames — the Qualcomm C2 behaviour from the 1.4.0 report — the bar filled while decoding into a dead encoder, hit the early-abort, restarted from 0%, and filled again for the configuration that actually worked. Two visible progress runs, one real compression.

### The fix

- **Progress now only moves after the current attempt's encoder has emitted a frame.** While an attempt is still unproven, the notification/in-app bar stays at 0% and shows what is being tried, e.g. `Compressing reel.mp4 · trying encoder semi-planar-byte/rich (2/5)…`. When a working configuration takes over, the bar moves once, smoothly, to 100%.
- **The waiting queue is de-duplicated by path+size** (in scan merging and again in the service). Overlapping watched folders (a preset folder plus the same folder picked manually) could queue the same file twice — compress, replace, then compress the already-shrunk output again as the “next” job. That second full progress run is gone too.

### Also in this release

- **The app learns your device's working encoder configuration.** The
  reporter's 1.4.0 log showed every file re-trying the dead flexible
  path first (300 frames, ~3-10 s wasted) before the working NV12 path.
  The configuration that produces frames is now remembered per codec,
  so from the second file on, compression starts with the working
  configuration: one progress run, no wasted pass.
- Host tests: **75 checks** (queue de-duplication + learned-config ordering).
- Still fully offline, no INTERNET permission, zero dependencies. Release assets remain APKs + `SHA256SUMS.txt` only.

### Downloads

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real Android phones |
| `Smooth-android-x86_64.apk` | Emulators and headless test rigs |
| `SHA256SUMS.txt` | Checksums for both |

Requires Android 8.0+ (API 26). Test APKs are signed with the Android debug key so they install anywhere.
