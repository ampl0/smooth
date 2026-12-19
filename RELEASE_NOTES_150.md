## Smooth v1.5.0 — phone-care monitoring that actually pauses compression

You asked whether battery protection was really implemented. Honestly, before this release it was only partial: checks at batch start and between files, nothing during a long encode. v1.5.0 implements it end to end.

### Monitor — see what compression costs your phone

- **Logs tab → “Phone right now”:** battery % and charging state, battery temperature, battery health and capacity, thermal status, Smooth's own RAM (PSS) and CPU time, and free phone RAM. Refresh updates it live.
- **During every batch**, Smooth samples the phone every 15 seconds into the internal log: battery %, temperature, thermal state, CPU % (since last sample), Smooth RAM, free RAM. Batch start and end get summary lines, including battery drain across the whole batch (`batteryDelta=-8%`) and average CPU — so afterwards you can see exactly what a batch cost.

### Guard — pause, never cancel, never cook the battery

New **Settings → Battery & heat → Guard battery & heat** (on by default), with a **“Pause unplugged below X%”** slider (5–50%, default 15%):

- Battery below your threshold while unplugged → compression **pauses mid-file**, holding the encode exactly where it is. Plug in (or charge above the threshold) and it resumes by itself. Nothing is cancelled, nothing restarts, no work is lost.
- Battery at **42°C or hotter** → pause, even while charging. Hot batteries age fast; this is the single biggest battery-life protector.
- Phone **thermally throttling** (SEVERE; MODERATE in Gentle mode) → pause until it cools.
- The progress notification always says why: `Paused — battery low (9% unplugged) · reel.mp4`.
- The old “Pause when hot” switch is replaced by this guard (Gentle mode still lowers encoder complexity and pauses earlier). Turning the guard off restores uninterrupted compression.

### Lighter on CPU

Unscaled frame copies (output size = source size, common for already-small videos) now use a bulk row-copy fast path instead of per-pixel buffer operations — identical output, less CPU heat per frame.

### Also in this release

- Host tests: **84 checks** (9 new for the guard decisions: low-battery, hot battery, thermal thresholds, guard-off, CPU math).
- Still fully offline, no INTERNET permission, zero dependencies. Release assets remain APKs + `SHA256SUMS.txt` only.

### Honest testing note

The headless guest has no real battery/thermal sensors and no extractor, so it can only prove the dashboard renders with “unknown” readings and that guarded batches still fail cleanly there. The decision logic is host-tested (84/84); the sensor reads and pause wiring are compile- and review-verified. On your phone, Logs → Phone right now shows real readings, and a batch log now starts with `phone at batch start: batt … temp … thermal …` so you can watch the guard working.

### Downloads

| File | For |
|---|---|
| `Smooth-android-arm64.apk` | Real Android phones |
| `Smooth-android-x86_64.apk` | Emulators and headless test rigs |
| `SHA256SUMS.txt` | Checksums for both |

Requires Android 8.0+ (API 26). Test APKs are signed with the Android debug key so they install anywhere.
