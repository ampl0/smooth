## Smooth v1.3.0 — your own presets, real dropdowns, a History you can experiment with

### What's new

- **Named custom presets.** Settings → **Custom presets** → **New preset**: give it a name and choose a **resolution cap**, **video bitrate**, **codec** (Auto / H.264 / HEVC) and **frame rate** from dropdown lists. The preset then appears by name (`◆ Reels 720`) in every mode list — use it globally, for a folder, or for a single waiting video. Edit or delete it at any time; a deleted preset falls back to a safe auto-bitrate plan instead of breaking a job.
- **Dropdowns instead of tap-to-cycle.** The per-video **Mode** row, the per-folder **Mode** row and the Settings codec/frame-rate rows are real dropdown lists now. No more tapping through twelve modes to reach the one you want.
- **A mode per waiting video.** Every row in *Waiting to shrink* carries its own Mode dropdown. Priority is **per-video → per-folder → global**, so "this one file, this one folder, everything else" needs no settings matrix.
- **More per folder.** Tap a folder row for its menu: **Compress all here**, **Rescan this folder**, **Change shrink mode…**, **Stop watching…**. The inline Mode dropdown stays one tap away.
- **History that lets you test presets.** Any entry's dialog now offers **Re-shrink with current preset…** (forget that one entry and rescan, so the file is offered again), and the History header offers **Forget & re-offer all (N) — test presets** to reset the whole queue at once. Files you deleted stay deleted — tombstones are preserved.
- **New launcher icon.** The supplied artwork is now the adaptive + legacy app icon, matching the in-app logo.
- **Encoder "no frames" hardening.** The transcode loop now has a bounded decoder idle guard and a bounded 90 s flush, and if an encoder reports *"encoder produced no frames"* it retries **exactly once** with a plain CBR encoder configuration instead of sitting at "processing" with no output. Any other error still fails fast and is recorded honestly in History.

### Also in this release

- Host test suite grew from 32 to **38 checks** — preset labels, explicit bitrate, original-resolution auto-VBR, missing-preset fallback, and `PRESET:<name>` planner resolution.
- **Releases now contain only the APKs and `SHA256SUMS.txt`.** All screenshots moved into the repository at [`docs/SCREENSHOTS.md`](docs/SCREENSHOTS.md), with the raw frames in `test-evidence/`, so evidence is versioned with the code and downloads stay small.

### Downloads

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real Android phones |
| `Smooth-android-x86_64.apk` | Emulators and headless test rigs |
| `SHA256SUMS.txt` | Checksums for both |

Requires Android 8.0+ (API 26). Test APKs are signed with the Android debug key so they install anywhere. Still **fully offline** — the app has no INTERNET permission.
