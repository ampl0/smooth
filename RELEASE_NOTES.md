## Smooth v1.0.0 — background video shrinker

Find the big videos in your folders and shrink them in place. No account, no uploads, no internet (the app has **no INTERNET permission**).

### What's in it

- **Watch folders** — presets (Download, Movies, Pictures, DCIM) or any folder via the system picker (SD cards included). Large videos (≥ your chosen minimum, default 5 MB) appear under *Waiting to shrink* with a pure-Java MP4 probe: size · duration · dimensions · estimated result.
- **Background compression** — MediaCodec decode → scale → H.264 encode → mux, with AAC audio copied through. Foreground service with live progress + completion notification; jobs keep running if you leave the app.
- **Replace or keep** — by default the shrunk file replaces the original in place (staged, atomic rename; SAF folders write-then-delete). Prefer keeping? One switch writes a `_smooth` copy instead.
- **Shrink presets** — Balanced (≤1280px longest side), Smaller (≤854px), percentage of original, or an explicit target MB.
- **Permanent History ledger** — every compression, failure, skip… and every file you delete from History stays as a tombstone ("remembers what deleted"). Compressed outputs never resurface as candidates.
- **"Compress with Smooth"** share target from any app; first run seeds a 5.8 MB demo clip so you can try everything immediately.

### Files

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real phones |
| `Smooth-android-x86_64.apk` | Emulators / headless rigs |

Checksums in `SHA256SUMS.txt`. Debug-signed test builds (install anywhere) — use your own upload key for a store. Android 8.0+ (API 26). Zero dependencies: framework APIs only.

### Honest limits (v1)

- Non-AAC audio tracks are dropped (most downloads are AAC, which is copied losslessly).
- Output is always H.264; rotation is preserved as an orientation hint.
- Verified headlessly (PenguDroid guest): UI, scan, probe, ledger, service lifecycle. Actual transcode output needs a real device — details in `TESTING.md`.

Full story: `docs/PROJECT-JOURNEY.md` · Reproduce it: `docs/AI-REPRODUCE-GUIDE.md`
