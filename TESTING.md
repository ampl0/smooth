# Testing — layered, cheapest first

Method follows `ampl0/pengudroid-fasttest` (run static checks before any
boot; never boot an emulator to read a symbol table). All numbers below
were measured in the build container (x86_64 Linux, 2 vCPU, headless).

## Layer 1 (done first here): host engine — no Android involved

Pure-Java engine classes (`VideoProbe`, `ScanEngine`, `Ledger`,
`CompressPlanner`, `FolderEntry`) compiled with plain `javac` and run on
the host JVM against ffmpeg-generated fixtures
(`bash tools/make_fixtures.sh`):

```
PASS fixtures present
PASS probe big non-null            size=6130607
PASS probe big dims 1280x720
PASS probe big duration ~8s        8000ms
PASS probe big codec avc1 / audio mp4a
PASS probe big bitrate ~6Mbps      6130 kbps
PASS probe big rotation 0
PASS probe small 320x240/3s        (moov-at-end file)
PASS probe rotated rotation 90     display=720x1280
PASS scan finds 2 big, skips tiny+txt; sorted desc; probe attached
PASS ledger round-trip (tabs/newlines/backslashes in paths survive)
PASS ledger totalSaved / knows() suppression / isOurOutput
PASS ledger tombstone remembers deleted; knows() ignores tombstone
PASS plan balanced (dims ≤1280, even, est 3.0MB < 5.8MB, willShrink)
PASS plan smaller (caps 854, est 1.3MB)
PASS plan percent 30 (~30% of original, ratio 0.30)
PASS plan target 2MB (est ≤2.6MB)
PASS plan unknown-probe safe default
PASS fitDims portrait cap + never-upscale
----
passed=29 failed=0
```

Two real bugs were caught at this rung (details in
`docs/PROJECT-JOURNEY.md` §9): the empty-`free`-box parse abort on
moov-at-end files, and ffmpeg 6.1 ignoring `-metadata rotate` (the
rotation fixture is now a byte-patched tkhd matrix).

## Layer 2: static checks (pengux triage, <1 s)

```
pengux triage app-x86_64-release.apk        (18 ms standalone, 6 ms in fastreport)
  package app.smooth, version 1.0.0 (1), sdk min 26 / target 34
  activity app.smooth.MainActivity
  dex 1 file(s), 41 classes            (after R8)
  assets 1 files, 6130607 bytes        (the bundled demo clip)
  native 0 lib(s)                      (framework MediaCodec only)
  perms POST_NOTIFICATIONS, FOREGROUND_SERVICE(_DATA_SYNC),
        READ_MEDIA_VIDEO, READ_EXTERNAL_STORAGE(maxSdk32)
        — notably NO android.permission.INTERNET
  manifest activities=1 services=1 providers=1 debuggable=false
```

## Layer 3: headless UI with PenguDroid FastTest v0.4.0

Kit: release tarball SHA-256 verified (`4665ca67…e312`); two setup
adaptations were needed (neither touches the app): copy `tools/` from a
source checkout (the tarball lacks `prepare-android17.py`) and
`apt install erofs-utils`. Runtime then provisions once (~2.3 GB cache).

Final release APK (`app-x86_64-release.apk`, 6,186,781 B):

```
pd-fastreport.sh
  1. triage            6.09 ms elapsed
  2. live boot         agent ready (first poll)
  3. ping median       13.9 ms (30 samples)
  4. screenshot+OCR    proof strings (below)
  5. MCP smoke         7/9 PASS; 2 FAILs are script-assertion mismatches
                       on correct payloads (apk_triage returned the full
                       triage JSON; ui_dump returned the live view tree) -
                       recorded here, not app defects
  6. virtual sensors   RESULT: OK (11 sensors enumerate/deliver/profile)
  total ladder         11.5 s
```

OCR proof (first screen, fresh prefix — reachable only after first-run
seeding, auto-scan, and the pure-Java probe all ran inside the guest):

```
Smooth / background video shrinker
● Watching 1 folder · auto-scan on
RECLAIM YOUR STORAGE
0 B saved yet
Large videos in your folders get shrunk in place — originals replaced, history remembered.
Waiting to shrink 1 · 5.8 MB
big-demo.mp4  5.8 MB · 0:08 · 1280×720 · → ~3.0 MB (−49%)
Last scan Dec 18, 12:28 · 1 folders · min 5 MB
```

### Tap-driven flow (label taps, final APK, no test hooks in the app)

```
host-seed reel-download.mp4 into the guest watch folder
  ~/.local/share/pengudroid/data/app.smooth/external_storage/Android/data/app.smooth/files/watch/
tap "Scan now"          → "Waiting to shrink 2 · 11.7 MB", "Shrink all (2)"
tap "reel-download.mp4" → detail dialog:
                          File/Folder/Size 5.8 MB/Duration 0:08/
                          Dimensions 1280×720/Bitrate 6.1 Mbps est./
                          Video avc1/Plan "720p · 3.0 Mbps · ~3.0 MB"/
                          Estimated "~3.0 MB (−49%)"/After "Original replaced in place"
tap "Compress now"      → CompressService created in guest (launch.log:
                          "service: creating app.smooth.CompressService");
                          job fails cleanly:
                          "job failed for reel-download.mp4:
                           java.io.IOException: extractor: Failed to instantiate extractor."
                          (guest has no media.extractor service - see spike)
tap "History"           → summary card + FAILED chip row rendered
ledger.txt on host      → FAILED⇥1797596838157⇥6130607⇥0⇥8000⇥<path>⇥⇥reel-download.mp4⇥
                          720p · 3.0 Mbps · ~3.0 MB⇥extractor: Failed to instantiate extractor.
tap Folders / Settings  → both screens render (counts, presets, picker;
                          radio presets, min-size seekbar)
```

Evidence: `test-evidence/guest-{home,detail,folders,settings}.png`
(720×1280 originals), `docs/screenshots/raw-*.jpg` (540×960 q82),
`docs/promo/promo-*.jpg`.

### The guest media spike (why transcode itself is not guest-verified)

A throwaway spike app (not shipped) established the ceiling before the
engine was written; full log in `docs/PROJECT-JOURNEY.md` §3:

- `MediaExtractor` (path and FileDescriptor): **dead** —
  `NuMediaExtractor: failed to create MediaExtractor` (no
  `media.extractor` binder service in the guest).
- `c2.android.avc.decoder`: works (frames decode, PTS correct).
- `c2.android.avc.encoder` (sync mode): accepts ~7 inputs, **never emits
  output samples** in the guest shim.
- `MediaMuxer`: instantiates and starts.

So the shipped `Transcoder` (extractor→decode→scale→encode→mux, the
standard on-device pipeline, sequential drain-while-waiting loop from
the spike) is verified for: structure, service lifecycle, failure
recording, and every pure-Java decision around it. Its output bytes are
a real-device claim.

## v1.0.1 quick wins (thumbnails, guards, History open/share, per-folder modes)

```
Host: engine unchanged — 29/29 PASS re-run on the v1.0.1 tree.
Static: triage 4.6 ms, version 1.0.1 (2), 47 DEX classes after R8,
        still no INTERNET permission.
Guest (final v1.0.1 APK, fresh prefix):
  home renders; thumbnail path exercised (retriever fails in guest →
  gradient fallback retained, no crash — frames appear on device).
  Folders: Mode chip cycles Global → Balanced (tap-proven, OCR-verified,
  persisted in prefs JSON "m" key).
  History: seeded COMPRESSED entry → detail shows Open file / Share file;
  tap Open is handled without crash (intent delivery itself is
  headless-unprovable, same limit as CleanVoice's share sheet).
  Storage guard + thermal pause: code paths reviewed; guard fires as a
  FAILED ledger entry with free-space numbers (device-verifiable only).
  UI polish pass (same build): magnifier scan icon, duration badge on
  candidate thumbs, thumbnails on History rows, tab count badges
  (Home=pending, History=compressed — screenshot-verified), empty-state
  icon tiles, contentDescriptions on icon buttons.
Evidence: test-evidence/guest-v101-{home,folders,history-detail}.png,
          test-evidence/ui-{home,history}.png

## v1.1.0 (folder jobs, resolution presets, battery/heat respect)

```
Host: 32/32 PASS (3 new planner checks: RES_480 cap, RES_1080
      never-upscale, near-lossless keeps res + preferCq + honest
      willShrink=false).
Guest (final v1.1.0 APK):
  Home multi-select: long-press row → selection bar (1 selected /
  Compress / Skip / Done), selected row highlighted, quick button hidden.
  Folders: Mode chip cycles Global→Balanced→Smaller→480p (tap+OCR);
  "Compress all here" → confirm dialog → Shrink → service FAILED entry
  whose plan (540p · 1.2 Mbps · ~1.3 MB) proves the per-folder 480p
  override reached CompressPlanner, not just the UI.
  Settings: 480p/720p/1080p/Near-lossless rows render; Battery & heat
  card below (Gentle / Pause-when-hot switches + FPS cap chip) uses the
  same switchRow proven since v1.0.
  Not guest-provable (unchanged): CQ encode itself, encoder complexity
  effect, thermal/battery behavior on real hardware.
Evidence: test-evidence/v11-{select,folders,settings,settings2,history}.png
```
```

## v1.2.0 (audio re-encode, HEVC/VBR, auto-watch, polish)

```
Host: 32/32 PASS (test-evidence/host-test.txt refreshed).
Encoder-mode experiment (host ffmpeg, synthetic testsrc2 fixture 720p/8s,
source 6.13MB — directional only, not camera content):
  x264 CRF23  2.76MB SSIM_All 0.9939 | x264 CRF28 1.44MB SSIM 0.9855
  x264 3.7Mbps (60%) 3.80MB SSIM 0.9967 | x265 CRF28 2.14MB SSIM 0.9901
  Read: quality modes reach near-equal SSIM at far smaller sizes on this
  fixture; bitrate mode is the most size-predictable. Defaults kept:
  VBR-with-ceiling for Balanced/Res presets when supported, CQ only for
  Near-lossless, strict bitrate for %/target-size modes.
Guest (final v1.0.1→v1.2.0 APK, fresh prefix):
  Home sort chips render with 2 candidates; tap "Newest" reorders
  (reel-download.mp4 first — downstream proof).
  WatchJobService.schedule() initially threw in-guest:
  "Can't call addTriggerContentUri() on a persisted job" — real Android
  restriction; fixed by dropping setPersisted (re-armed on launch),
  re-verified: 0 schedule failures.
  Settings: Auto-shrink switch + Battery & heat card render (screenshot);
  completion notifications now carry a History action (tap target in
  MainActivity via "tab" extra).
  Audio re-encode + HEVC encode: NOT guest-provable (extractor dead,
  sync encoder silent — same ceiling as before); packet-remux and
  configure-fallback chains are compile+review verified only.
Evidence: test-evidence/v12-settings.png (+ OCR records for sort)
```

## v1.3.0 (named presets, dropdowns, folder menu, History re-shrink, encoder retry)

```
Host: 38/38 PASS (test-evidence/host-test.txt).
  New this version: CustomPreset labels ("720p (1280px) · 1.5 Mbps ·
  H.264", "Original · Auto (from source) · HEVC"), custom cap + explicit
  bitrate, original-res + auto VBR, missing-preset fallback, and the
  planner path used by PRESET:<name> overrides.
Static: triage on the final APK — version 1.3.0 (5), 1 activity, 1
  service, 1 provider, still NO android.permission.INTERNET.
Guest (final v1.3.0 APK; prefix seeded with one named preset "720"
  [1280px cap, 2.0 Mbps, H.264, 30 fps] and the demo watch folder):
  Home: every waiting row has a Mode Spinner; with an override stored
  the row reads "Mode ◆ 720" and the plan dialog resolves
  "720 · 720p · 2.0 Mbps · ~2.0 MB" (OCR-verified).
  Folders: folder row shows the same "◆ 720" dropdown; tapping the row
  title opens the row menu — "Compress all here", "Rescan this folder",
  "Change shrink mode...", "Stop watching...", "Cancel".
  Settings: saved preset row renders ("720  Edit  Original · Auto (from
  source) · Auto"), and the guest prefs file on disk contains
  custom_presets / active_preset — the UI→prefs→planner chain is real,
  not just painted.
  History: a tap-driven compress of the demo (guest extractor absent →
  FAILED) produces an entry whose detail shows the preset plan,
  "Re-shrink with current preset…" and "Forget entry"; the tab header
  shows "Forget & re-offer all (1) — test presets". ledger.txt confirms
  the FAILED line.
  Encoder "no frames": NOT guest-exercisable (the guest extractor dies
  before the encoder is reached). The bounded idle guard, 90 s flush and
  the single plain-CBR retry are compile + review verified; the failure
  text is matched exactly ("encoder produced no frames").
Guest automation limits hit again: `cmd text` remaps keycodes through
  the guest IME (only digits map 1:1), and a Spinner inside an
  AlertDialog dismisses the dialog instead of opening its popup, so
  in-dialog dropdowns are proven by code review, not taps. Top-level
  Spinners, tabs, rows and buttons are all tap/click_text verified.
Evidence: test-evidence/v13-*.png; gallery in docs/SCREENSHOTS.md.
```

## v1.3.1 (encoder input path, muxer safety net, conclusive diagnostics)

```
Host: 49/49 PASS (test-evidence/host-test.txt; the 11 new checks cover
  EncoderDiagnostics: colour-format preference flexible > semi-planar >
  planar, empty/unknown lists, format names/lists, the no-frames message
  keeping its historic prefix and carrying encoder/mime/format/dims/
  bitrate/fps/pass/fed/out/muxStarted/bytes, and the retry contract
  firing only on that prefix).
Static: triage on the final APK — package app.smooth, version 1.3.1 (6),
  65 dex classes, min 26 / target 34, 1 activity, 2 services, 1 provider,
  still NO android.permission.INTERNET, 16.6 ms.
Guest (final v1.3.1 APK, same seeded prefs + demo watch folder):
  Home renders ("0 B saved yet", "Waiting to shrink 1 · 5.8 MB",
  "reel-download.mp4 → ~2.0 MB (−65%)"); detail dialog opens; Compress
  now still fails with "extractor: Failed to instantiate extractor." —
  identical to v1.3.0, i.e. the guest never reaches the encoder, so the
  changed encoder path is not exercised here.
  History shows "0 compressed · 2 failed" and the FAILED ledger lines.
  This is a launch/regression check, not proof of the fix.
Encoder "no frames": still NOT guest-exercisable (no media.extractor
  service in the guest image). The v1.3.1 changes are host-tested where
  they are pure (colour-format choice, retry contract, message shape) and
  review-verified where they touch android.media (feed every decoded
  Image, byte-buffer I420/NV12 fallback, muxer start from the first real
  sample, 90 s flush flag). Real verification needs a phone whose logcat
  shows the new "[encoder ... fed=... out=...]" line.
Evidence: test-evidence/v131-*.png.
```

## v1.4.0 (encoder ladder, internal log, batch cancel, typed sizes/CRF)

```
Host: 70/70 PASS (test-evidence/host-test.txt). The 21 new checks cover
  the attempt ladder order/filtering (flexible-image -> semi-planar-byte
  -> planar-byte -> plain variants), CRF->CQ quality mapping, monotonic
  pts correction, the attempt-failure predicate, the v1.4.0 no-frames
  message fields, dimension parsing (720p/854w/480h/1280/1280px/854x480,
  invalid throws, huge clamps), planner outcomes for height/exact/CBR/
  CRF presets, legacy preset defaults, the AppLog ring buffer + file
  mirror + clear, and 600-char ledger error round-trips.
Static: triage on the final APK — package app.smooth, version 1.4.0 (7),
  67 dex classes, min 26 / target 34, still NO android.permission.INTERNET,
  6.3 ms. Gradle assembleRelease green.
Guest (final v1.4.0 APK, cold pengu profile, seeded demo file):
  Home shows the new Select + Cancel all waiting chips and per-row ✕;
  the 5-tab bar includes Logs. A Compress-now attempt fails in the guest
  extractor as always (recorded FAILED, extractor: Failed to instantiate
  extractor.), and the Logs tab + smooth-log.txt prove the internal log
  path end to end, including "encoder attempt 1/5: flexible-image/rich"
  and the advertised-format list from the guest encoder.
  Selection mode (two-row bar after a layout fix) -> All -> Cancel shrink
  opens the confirm dialog; the guest tap on the duplicated button text
  dismissed the dialog instead (known guest targeting limit). The
  Cancel-all-waiting path (unique button text) was driven to completion:
  SKIPPED ledger entry written and "batch cancel: removed all 1 waiting
  videos" appended to the internal log.
  The preset editor opens and scrolls through Custom size, Quality
  mode, CRF, exact bitrate/fps, keyframe and audio fields. A preset
  seeded directly into guest prefs with the new JSON keys
  (qm=3 CRF 23, dk=1 dv=720, gop=5, abr=192) renders in Settings as
  "720p (height) · Auto (from source) · H.264 · CRF 23 · 30 fps ·
  keyframe 5s · audio 192k", proving serialization loads.
  Still NOT guest-exercisable: any real encode (no media.extractor
  service), so the ladder's success on Qualcomm hardware remains to be
  confirmed by the reporter's phone via the new Logs tab.
Evidence: test-evidence/v140-*.png.
```

## v1.4.1 (progress gating + queue dedupe)

```
Host: 75/75 PASS (test-evidence/host-test.txt; new dedupeCandidates and
  learned-config preferAttempt/key checks). The progress gating itself is Transcoder/CompressService
  wiring (framesOut>0 gate + onStatus), compile-verified via Gradle;
  the guest cannot run a real encode to show the bar moving, and its
  compress attempt still stops at the guest extractor limit, which now
  also exercises the onProgress(0)/onStatus attempt-start path without
  crashing. A short guest launch regression pass was run on the final
  APK (Home/Logs render, no crash).
Mechanism (code-read): progress was emitted from decoder pts on every
  ladder attempt (Transcoder decode loop), so a silent attempt filled
  the bar and the next attempt restarted it. v1.4.1 gates emission on
  framesOut>0, resets to 0 with an attempt status at each try, and
  lands on 100% after a successful flush-only encode.
```

## v1.5.0 (phone guard + monitor)

```
Host: 84/84 PASS (test-evidence/host-test.txt; 9 new PhoneGuard checks:
  healthy proceeds, low-unplugged pauses, charging-low proceeds, hot
  battery pauses even plugged, thermal SEVERE pauses, Gentle pauses at
  MODERATE while normal does not, guard-off never pauses, CPU% between
  samples, labels/summary formatting).
Static/compile: Gradle assembleRelease green (PhoneMonitor is
  android-only and excluded from the host javac list; PhoneGuard is in).
Guest (final APK): Logs tab "Phone right now" card renders with the
  guest's unknown/sentinel battery+thermal readings without crashing;
  Settings Battery & heat shows the Guard switch + threshold slider;
  a compress attempt still stops at the guest extractor limit, now
  with phone-at-batch-start log lines around it. The guest has no real
  battery/thermal sensors and no extractor, so a real pause/resume
  cycle and real readings remain device-only verification.
Evidence: test-evidence/v150-*.png.
```

## Layer 4: real device (not done here)

Actual transcode quality/speed, SAF write-back + delete, preset-folder
permission flows, notification rendering, and share-import from other
apps need a phone. The code paths are the same ones exercised above
minus the codec/extractor steps; nothing in Layers 1–3 is claimed as a
substitute.

## What headless testing cannot prove here

Per the kit: real encode/decode output (guest extractor service absent,
sync encoder silent), SAF/provider permission dialogs on a real system,
and store-grade signing. Those are explicitly **not** claimed as verified.
