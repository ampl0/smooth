## Smooth v1.0.1 — quick wins + UI polish

### What's new

- **Real video thumbnails** on waiting rows and History entries (cached frames; gradient fallback where a frame can't be read, e.g. headless guests).
- **Per-folder shrink modes** — tap a folder's Mode chip on the Folders tab to override the global preset for that folder only (Global → Balanced → Smaller → % → Target MB).
- **History Open / Share** — open or share any compressed result straight from its History entry.
- **Safety guards** — jobs refuse to start without enough free space for the output (recorded as a FAILED entry with the numbers), and pause briefly under severe thermal throttling.
- **UI polish** — magnifier icon for Scan, duration badge on thumbnails, tab count badges (Home = waiting, History = compressed), empty-state icon tiles, accessibility labels on icon buttons.

Everything from v1.0.0 carries over: background MediaCodec compression replacing originals in place, permanent History ledger with delete tombstones, SAF/system-picker folders, fully offline (no INTERNET permission).

### Files

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real phones |
| `Smooth-android-x86_64.apk` | Emulators / headless rigs |

Checksums in `SHA256SUMS.txt`. Debug-signed test builds — use your own upload key for a store. Android 8.0+ (API 26).

### Verification

Host engine 29/29 · static triage 4.6 ms (no INTERNET) · headless guest: mode-chip cycle tap-proven, History Open/Share rendered + tap-safe, tab badges screenshot-verified. Details: `TESTING.md` → "v1.0.1 quick wins".
