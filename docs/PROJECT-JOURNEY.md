# Project journey — from idea to v1.0.0 (the whole story in one file)

This document consolidates everything that was asked, researched, built,
tested, fixed and published — in order. Deep dives live in the linked
files; this is the map.

Companion docs: [`IDEA-AND-PROCESS.md`](IDEA-AND-PROCESS.md) (v1.0
architecture rationale + UI design system) ·
[`AI-REPRODUCE-GUIDE.md`](AI-REPRODUCE-GUIDE.md) (step-by-step
reproduction) · [`../TESTING.md`](../TESTING.md) (measured test results) ·
`test-evidence/` (raw captures).

---

## 1. The original ask

> Plan and create a share on my GitHub new repo using GH_TOKEN. Idea: an
> Android app, smooth in the background, detects and compresses video like
> what I downloaded from Instagram (only large ones downloaded in a folder,
> and replaces them — able to do it later — remembers what deleted), and
> many features. Fully document your journey and development like
> https://github.com/ampl0/cleanvoice/tree/main/docs, and use their
> development experience. Test with https://github.com/ampl0/pengudroid-fasttest

Interpreted as: a background video shrinker that watches download folders,
replaces big originals with compressed versions by default (keep-original
optional), runs jobs later/in background, and keeps a permanent ledger —
including tombstones for files deleted from History. Plus, from the
follow-up: **a really good UI**, planned as a first-class deliverable
(section 5), not bolted on.

## 2. Research findings that shaped everything

From [`ampl0/cleanvoice`](https://github.com/ampl0/cleanvoice) (the
development template):

- **Test cheapest first**: static checks (<1 s) → host engine (seconds) →
  headless PenguDroid UI (~8–32 s) → real device (only for what headless
  fundamentally cannot prove). Never boot a runtime to read a symbol table.
- **Pure Java + Android Views, zero AndroidX**: smaller APK, and the engine
  classes stay Android-free so they unit-test on a desktop JVM.
- **Prove downstream**: OCR a string reachable only after the risky code
  ran; check files written by the guest; never trust an exit code.
- **Guard every notification call**: binder-less guests NPE inside
  `getNotificationChannel` and killed service creation in CleanVoice v1.2 —
  the fix pattern is reused verbatim in `CompressService`.
- Docs structure: README with promo triptych, `PROJECT-JOURNEY` /
  `IDEA-AND-PROCESS` / `AI-REPRODUCE-GUIDE`, `TESTING.md` with layered
  numbers, `test-evidence/`, CI build workflow, per-ABI debug-signed
  release APKs + `SHA256SUMS.txt`.

From [`ampl0/pengudroid-fasttest`](https://github.com/ampl0/pengudroid-fasttest)
(the test rig, release v0.4.0):

- `pengux triage` answers byte-level questions in ~6–18 ms (perms, dex
  classes, components) without booting ART.
- `pengux-live-run.sh` + agent channel: `ping` (~14 ms median here),
  `click_text` by label (coordinate-free taps), `shot` PNGs, MCP server.
- The guest is a real ART process on an Android 17 x86_64 runtime with a
  per-package prefix; app-private files land under
  `~/.local/share/pengudroid/data/<pkg>/…` and external-files under
  `…/external_storage/Android/data/<pkg>/files/` — **host-visible**, which
  makes seeding test videos and reading the ledger trivial.
- Documented guest limits (verified again here, section 3): no
  `media.extractor` service, and the sync-mode software encoder path
  stalls. Neither blocks UI/scan/ledger verification.

From the SD-card/SAF world (framework only):

- Preset folders (`Download`, `Movies`, …) are plain paths; on modern
  Android they need `READ_MEDIA_VIDEO` (media) or manual all-files access.
- Arbitrary folders (incl. SD) work permission-free via the system picker +
  persistable URI grants, using `DocumentsContract` directly — no AndroidX
  `DocumentFile` needed. Writes go through `createDocument` +
  `openOutputStream`; replacing = write new file, then delete the old doc.

## 3. The spike that decided the architecture (before any app code)

A throwaway app (`app.smooth.spike`, not shipped) tested the compression
pipeline inside the PenguDroid guest with a generated 640×360 H.264+AAC
clip, in three iterations:

| Attempt | Result |
|---|---|
| MediaExtractor (path, then FileDescriptor) → decode → encode → mux | **Dead at step 1**: `NuMediaExtractor: failed to create MediaExtractor` — the guest has no `media.extractor` binder service (`serviceName: media.extractor`, thread pool 0) |
| Raw H.264 Annex-B feed → `c2.android.avc.decoder` → scale → encode → mux (interleaved polling loop) | Decoder works (first frame 640×360, correct PTS); pipeline exited after 1 frame — soft decoder attaches EOS early when input is flooded |
| Sequential feed/drain (feed chunk → drain one frame → feed encoder draining outputs meanwhile) | Frames flow (0/33333/66666 µs PTS correct, muxer starts) but the **encoder starves after ~7 inputs**: accepts input, never emits output samples in sync mode in the guest |

Codec inventory in the guest is real (`c2.android.avc.decoder/encoder`,
`c2.android.hevc.*`, `OMX.google.*` fallbacks), and `MediaMuxer`
instantiates fine. Conclusion carried into v1.0:

- The **device** engine is the standard extractor→codec→muxer pipeline
  with the sequential drain-while-waiting pattern (robust on real codecs).
- The **guest** can verify everything except actual transcode output:
  triage, boot, UI, pure-Java probe/scan/ledger, service lifecycle, and a
  tap-driven compress that fails cleanly at the extractor and is recorded
  in History. This mirrors CleanVoice's honest headless limits exactly.

## 4. v1.0 — first working app

Four-tab Views app (no AndroidX/Compose, zero dependencies):

- **Home** — status pill, gradient hero (`RECLAIM YOUR STORAGE`, total
  saved, Scan now / Shrink all CTAs), *Waiting to shrink* rows (size ·
  duration · dimensions · estimated result), last-scan line.
- **Folders** — how-it-works card, watched-folder cards with found counts,
  preset chips (+Download/+Movies/+Pictures/+DCIM), system-picker button.
- **History** — total-saved summary, filter chips (All/Compressed/Failed/
  Skipped/Deleted), rows with orig→new sizes; tap for details, delete-file
  (leaves a DELETED tombstone), forget-entry.
- **Settings** — shrink presets (Balanced/Smaller/Percentage/Target MB)
  with conditional seekbars, minimum-size seekbar, replace-vs-keep
  switches, auto-scan, charging-only, folder-access shortcuts, about +
  clear-history.

Engine: pure-Java `VideoProbe` (MP4 box walker), `ScanEngine`,
`Ledger` (escaped TSV, atomic save), `CompressPlanner` (4 modes);
Android side: `Transcoder` (extractor→decoder→YUV scale→encoder→muxer,
AAC copy via second extractor), `SafFolders` (DocumentsContract),
`CompressService` (foreground `dataSync`, guarded notifications, static
state + Activity ticker), `SmoothPrefs`, `SmoothProvider` (framework
share provider). First-run seeding copies a bundled 5.8 MB demo clip into
the watch folder so the app shows value immediately. Per-ABI splits
(arm64-v8a / x86_64, ~6.2 MB each, mostly the demo asset), **no INTERNET
permission** (offline by construction).

Hurdles hit *during* v1.0 (full detail in IDEA-AND-PROCESS.md):

- MP4 probe silently returned null for moov-at-end files: an empty `free`
  box (size == header) tripped the anti-loop guard and parsing stopped
  before `moov`. Found via a debug box trace; fixed by comparing against
  the previous position, not the content start.
- ffmpeg 6.1 **ignores** `-metadata rotate=90` on stream copy (identity
  tkhd matrix verified byte-wise). The rotation fixture is now produced
  by patching the tkhd matrix directly in `tools/make_fixtures.sh`.
- Vector drawables tinted with `?attr/colorControlNormal` fail AAPT
  without AndroidX. Fix: no `android:tint` in vectors; tint in code.
- Hero CTA pill text wrapped to two lines / ellipsized the count. Fix:
  hug-content centered buttons + single-line labels (verified in-guest).
- The PenguDroid 0.4.0 release tarball lacks `tools/prepare-android17.py`
  (setup fails with "cannot find tools/prepare-android17.py"); the script
  ships in the source repo's `tools/`. Fix: copy `tools/` from a source
  checkout next to the release binaries, `apt install erofs-utils`, then
  `pengux-setup.sh` provisions the runtime cached for reuse. Documented in
  AI-REPRODUCE-GUIDE so the next agent doesn't rediscover it.

## 5. The UI plan (designed, then built, then screenshot-verified)

Design tokens (full rationale in IDEA-AND-PROCESS.md §UI design system):
background `#EEF4F7`, ink `#10222E`, accent `#0E7490`, deep accent
`#083F52`, hero gradient `#1198B8→#0E7490→#083F52` at 315°, saved-green
`#12805C`, white cards 20dp radius + 1dp `#DCE7EC` border, pill CTAs
(28dp radius), custom vector icons tinted in code, ≥40dp touch targets.

Layout: brand app-bar (gradient logo tile + wordmark) always visible;
job-progress strip appears under it on every tab while the foreground
service runs; content pages scroll; bottom tab bar (Home/Folders/
History/Settings) with selected pill highlight.

Verification loop used the guest throughout: shot → inspect → fix
(pill wrap, meta truncation) → re-shot. Final captures fed the promo
round (section 6); originals kept in `test-evidence/`.

## 6. Testing v1.0 (the kit method, rung by rung)

| Rung | Result |
|---|---|
| Host engine | **29/29 PASS**: probe vs ffmpeg fixtures (dims/duration/codec/bitrate, moov-at-end, 90° rotation + display dims), scan finds/skips/sorts, ledger escape round-trip + tombstone semantics, planner (balanced/smaller/percent/target math, even dims, never upscale) |
| Static | `pengux triage` 18 ms (then 6 ms on fastreport): 41 DEX classes after R8, min26/target34, perms list has **no INTERNET**, 1 activity + 1 service + 1 provider |
| Headless boot | Agent ready in ~1–2 s of polling; ping median **13.9 ms**; OCR of first screen shows “0 B saved yet”, “Waiting to shrink 1 · 5.8 MB”, “big-demo.mp4 … ~3.0 MB (−49%)” — strings reachable only after first-run seeding + auto-scan + pure-Java probe all ran **in the guest** |
| Tap flow (no autopilot code in app) | `click_text "Scan now"` after host-seeding `reel-download.mp4` into the guest watch folder → “Waiting to shrink 2 · 11.7 MB”; tap row → detail dialog (probe + plan + estimate); tap **Compress now** → `CompressService` created in guest, job fails at extractor (guest limit, section 3) and lands in History as FAILED with plan + error; ledger file verified on host byte-for-byte |
| Tabs | Folders (counts, presets, picker), History (summary + FAILED chip), Settings (presets + seekbar) all rendered and tapped by label |
| MCP ladder | `pd-fastreport.sh`: triage → boot → ping → screenshot+OCR → sensors OK; MCP smoke 7/9 with 2 script-assertion mismatches whose payloads were actually correct (full triage JSON, live view tree) — recorded as kit-script strictness, not app defects (see TESTING.md) |
| Real device | **Not claimed**: transcode speed/quality, SAF write-back, preset-folder permissions, share-sheet completion — none are provable headless |

## 7. Screenshots round — from raw dumps to Play-style promos

Following the CleanVoice recipe:

1. Captured clean in-guest (kit live-run already sets
   `MANGOHUD_CONFIG=no_display=1`, so no overlay is baked in).
2. Compressed raws to 540×960 JPEG q82 in `docs/screenshots/raw-*.jpg`;
   originals stay in `test-evidence/`.
3. Generated promos with `tools/make_promo.py` (Pillow): teal gradient,
   kicker pill, headline, subcopy, phone frame with soft shadow, footer
   stat pill.
4. README shows the centered triptych at 300 px wide with captions.

### Shot inventory (current, verified with PIL)

| File | Shows |
|---|---|
| `docs/promo/promo-1-home.jpg` (91 KB, 720×1280) | “Big downloads, half the size” + home hero, footer demo stat |
| `docs/promo/promo-2-plan.jpg` (74 KB, 720×1280) | “Know before you shrink” + candidate detail dialog |
| `docs/promo/promo-3-folders.jpg` (95 KB, 720×1280) | “Download. Movies. Any folder.” + Folders screen |
| `docs/social-preview.jpg` (81 KB, 1200×630) | GitHub social card: wordmark, tagline, home phone |
| `docs/screenshots/raw-home.jpg` (56 KB, 540×960) | Raw home capture (promo 1 source) |
| `docs/screenshots/raw-detail.jpg` (37 KB, 540×960) | Raw detail-dialog capture (promo 2 source) |
| `docs/screenshots/raw-folders.jpg` (66 KB, 540×960) | Raw folders capture (promo 3 source) |
| `docs/screenshots/raw-settings.jpg` (55 KB, 540×960) | Raw settings capture |
| `docs/web-shots/*.jpg` (27–63 KB, 540×960 / banner 1200×630, q75–80 progressive) | Web-optimized shots (screens + promos + banner); also attached to the v1.0.0 release |
| `test-evidence/guest-*.png` (720×1280) | Original guest captures (provenance) |

Regenerate any time: capture raws per AI-REPRODUCE-GUIDE, resize to 540px
JPEG, run `python3 tools/make_promo.py`.

## 8. Publishing

- **This repo:** https://github.com/ampl0/smooth — code, docs,
  screenshots, CI (host tests + APK build), 9 discoverability topics
  (android, background-service, instagram, java, media-codec, offline,
  privacy, storage, video-compressor).
- **Release:** v1.0.0 — arm64 + x86_64 APKs (6,186,781 B each; identical
  bytes since there are no native libs), `SHA256SUMS.txt`, promo images
  attached. `releases/latest/download/…` links in the README resolve to it.

## 9. Bugs & pitfalls — the complete hit list

Every failure actually hit during this project. “Verified” = the fix was
exercised, not just coded.

### Engine / probing

| # | Symptom | Root cause | Fix | Verified by |
|---|---|---|---|---|
| 1 | Probe returns null for moov-at-end MP4s (small.mp4, copied files) | Empty `free` box (size == header) made `nextPos == contentStart`, tripping the anti-loop `break` before `moov` | Guard compares against previous box position | Host test: small.mp4 320×240/3s PASS |
| 2 | Rotation fixture probes rot=0 | ffmpeg 6.1 ignores `-metadata rotate` on stream copy | Patch tkhd matrix bytes in `make_fixtures.sh` | Host test: rot=90, display 720×1280 PASS |
| 3 | Audio trak could erase video rotation/dims | tkhd read unconditionally per trak; audio tkhd is identity/0×0 | Only nonzero dims and nonzero rotation are recorded | Code review + fixtures |
| 4 | Planner could upscale unknown sources | Plan dims used blindly | Transcoder re-fits dims from extractor format with `fitDims` (never upscale) | Host `fitDims` tests |

### Android / UI

| # | Symptom | Root cause | Fix | Verified by |
|---|---|---|---|---|
| 5 | AAPT: `attr/colorControlNormal not found` | Vector `android:tint="?attr/…"` needs AndroidX attr | No tint attr in vectors; `setColorFilter` in code | Build passes |
| 6 | “Shrink all (1)” wrapped to 2 lines, then ellipsized | Equal-weight CTA buttons squeezed the label | Hug-content buttons, centered row, single-line label | Guest re-shot: fits |
| 7 | Candidate meta truncated folder name mid-word | Meta line crowded (size·dur·dims·folder) | Folder dropped from meta (shown in detail dialog) | Guest re-shot |
| 8 | Two mirrored switches (Replace/Keep) could disagree visually | Independent switch states for one property | Toggling either rebuilds the screen | Code review |
| 9 | R8 could strip framework-created classes | Service/provider/activity instantiated by system | Explicit keeps in `proguard-rules.pro`; final release boot verified in guest | pd-fastreport on release APK |

### Compression pipeline (guest spike, section 3)

| # | Symptom | Root cause | Fix | Verified by |
|---|---|---|---|---|
| 10 | `Failed to instantiate extractor` (path and fd) | Guest has no `media.extractor` service | None possible in guest; device path unchanged; failure recorded in ledger | Spike logs + guest History entry |
| 11 | Interleaved loop exits after 1 decoded frame | Soft decoder EOS quirk when input flooded | Sequential feed/drain pattern in `Transcoder` | Spike 3: frames flow with correct PTS |
| 12 | Encoder starves after ~7 inputs in guest | Sync-mode soft encoder never emits output in guest shim | Drain-while-waiting for input buffers (device-correct); guest limit documented | Spike 3 log decoded=7 starved |

### Test harness / environment

| # | Symptom | Root cause | Fix | Verified by |
|---|---|---|---|---|
| 13 | `pengux-setup.sh`: “cannot find tools/prepare-android17.py” | Release tarball ships binaries+scripts but not `tools/`; runtime prep needs the script from the source repo | Copy `tools/` from a source checkout beside the binaries; set `PENGUDROID_PREPARE_SCRIPT` if needed | Setup completes, runtime cached |
| 14 | `missing fsck.erofs` during runtime prep | `erofs-utils` not installed | `apt install erofs-utils` (also needs `debugfs` on PATH) | Runtime prepares (~2.3 GB cache) |
| 15 | Shell kills itself with `pkill -f <pattern>` | The shell's own command line contains the pattern | `pkill -u pengu` (by user) instead of `-f` | Learned once, documented, not repeated |
| 16 | Live-run session dir wiped between captures | `pengux-live-run.sh` does `rm -rf` on the session dir | Copy shots out of the session dir immediately | All final shots in `test-evidence/` |
| 17 | MCP smoke “FAIL” on correct payloads | Smoke script asserts exact shapes/keys | Record honestly in TESTING.md; payloads quoted | pd-fastreport output |

## 10. Current state & honest limits

- App: v1.0.0 (versionCode 1), Android 8+, offline (no INTERNET
  permission), debug-signed test builds (use your own upload key for stores).
- Engine: MediaExtractor→MediaCodec→MediaMuxer with AAC copy; pure-Java
  probe/ledger/planner host-verified (29/29).
- Guest-verified: triage, boot, all four screens, seeding, scan, detail,
  service start, FAILED-ledger write, ledger file on host.
- Not device-verified: actual transcode output bytes/quality/speed, SAF
  write-back + delete, preset-folder permission flows, share-import from
  other apps, notifications on a real device.
- v1 audio: AAC copied; other audio codecs dropped (noted in UI-facing
  docs). HEVC→H.264 re-encode; rotation kept as orientation hint.

## 11. Where to go next

- Reproduce everything: [`AI-REPRODUCE-GUIDE.md`](AI-REPRODUCE-GUIDE.md)
- Why the architecture looks like this: [`IDEA-AND-PROCESS.md`](IDEA-AND-PROCESS.md)
- Numbers + evidence: [`../TESTING.md`](../TESTING.md)
- Future ideas: non-AAC audio re-encode (decode→AAC encode in the same
  loop), HEVC output mode when the device encoder supports it, watch via
  MediaStore `ContentObserver` for truly automatic scans, charge/wifi
  smart scheduling, store listing assets from `docs/promo/`, upload-key
  signing.

## 12. v1.3.0 — named presets, dropdowns, and a History you can experiment with

After v1.2.0 the asks came in two waves: a design wave (use the provided
artwork as the app logo, "custom codecs and codes and presets", dropdowns
instead of tap-to-cycle for folders, "more options while tap on folder",
refresh the README, and stop attaching screenshots to releases) and a bug
wave from actually using the app:

1. "can't recompress videos existing in history — to test some presets I
   have to tap *forget entry* one by one";
2. "able to set compression mode for each video listed waiting";
3. "'encoder produced no frames' on every compression, no output after
   the process ends (shows progress)".

### 12.1 The logo

The supplied artwork is a 640×861 RGB image. Android wants two things: a
legacy square icon and an adaptive icon with separate background and
foreground layers. The foreground PNG was rendered at 432×432 with the
subject centred inside the 66% safe zone, the background is a flat
`#FCF4EB` (`drawable/ic_launcher_bg.xml`), and legacy `mipmap-*/ic_launcher(.round).png`
were generated per density. `mipmap-anydpi-v26/ic_launcher.xml` was
rewritten to reference the new layers, and the manifest gained
`android:roundIcon`. The guest screenshot of the header confirmed the
icon renders before any release work.

### 12.2 Presets as data, not as modes

v1.0–v1.2 modelled a shrink mode as an enum (`BALANCED`, `RES_720`, …).
Named presets don't fit an enum: users create them at runtime, name them,
and expect them to appear in lists. So the model became:

- `CustomPreset` — name, resolution cap (0 = original), video bitrate
  (0 = auto), codec (auto/H.264/HEVC), frame-rate cap. Serialized as
  compact JSON (`{"n":"720","cl":1280,"br":2000,"co":1,"f":30}`).
- `SmoothPrefs` — `presets()` list, `activePresetName()`, and the key
  `PRESET:<name>` as a *mode string*. Every existing mode consumer keeps
  working: a folder's `m` value, a per-video override, and the global
  mode all accept the same string.
- `CompressPlanner.Mode.CUSTOM` plus a preset overload — the enum entry
  says "use a preset"; the preset object supplies the numbers.
- `SmoothPrefs.planForCandidate()` resolves precedence **per-video
  override → folder mode → global mode**, then maps `PRESET:<name>` to
  the saved preset (falling back to a safe auto-bitrate plan if the
  preset was deleted).

That single prefix is why one dropdown implementation can offer *Global,
eight built-ins, and every saved preset* everywhere: `modeDropdownItems()`
returns labels (`◆ 720`), `modeDropdownIndex()` maps a mode string back to
a list position (index ≥ 9 → presets), and `modeDropdownValue()` maps a
position back to a mode string. No per-screen special cases.

### 12.3 Dropdowns, and a menu on the folder row

Tap-to-cycle was fine with four modes and hostile with twelve. The folder
row's Mode chip became an inline `Spinner`, the per-video Mode row became
a `Spinner` (new: a waiting video can now carry its own mode), and the
Settings codec/FPS chips became dropdowns too. The folder row itself got
an options menu — *Compress all here*, *Rescan this folder*, *Change
shrink mode…*, *Stop watching…* — so the row tap does the "more options"
job while the inline dropdown stays one tap away.

### 12.4 History: experiment, then reset

Two additions, both tiny in code and large in workflow:

- `Ledger.forgetShrinkResults()` drops every non-`DELETED` entry and keeps
  tombstones (a deleted file must stay deleted), returning the count.
- History header: **Forget & re-offer all (N) — test presets**; entry
  dialog: **Re-shrink with current preset…** (forget just this entry and
  rescan, so the file is offered again).

So the loop "try preset A on the queue → forget all → try preset B" is
two taps, and a single stubborn file can be retried without touching the
rest.

### 12.5 The "encoder produced no frames" hunt

The report was precise: progress runs, then nothing, on every attempt.
Reading the pipeline against the guest spike notes found three ways to
reach that state, and all three were addressed:

- **No idle bound.** `dequeueOutputBuffer` on a decoder that never emits
  (or an encoder that never accepts) could spin forever. Now the decoder
  loop has an idle guard that gives up cleanly and falls through to the
  flush path.
- **Unbounded flush.** The end-of-stream flush loop could wait forever
  for an EOS that a broken encoder never sends. It now has a 90 s
  deadline and logs frames-encoded when it expires.
- **One encoder config, no fallback.** Some encoders reject VBR/CQ
  configuration and then produce zero frames. `transcode()` now catches
  exactly `"encoder produced no frames"`, logs it, and retries **once**
  with `plainEncoder=true` (baseline CBR, no profile/level extras). Any
  other exception propagates unchanged — no silent retry loops.

`framesEncoded == 0` still raises the same honest error if the retry also
fails, so the ledger records a real failure instead of a stuck progress
bar. This is code-review + compile verified; the guest cannot reach the
encoder (its extractor service is absent), so the fix is a real-device
claim and is stated as such in `TESTING.md`.

### 12.6 Verification and release shape

Host tests grew from 32 to 38 checks (preset labels, explicit bitrate,
original-res auto VBR, missing-preset fallback, `PRESET:` resolution).
The guest pass exercised the preset editor, the saved-preset row, the
per-video `◆ 720` label, the folder `◆ 720` dropdown, the folder row
menu, the History batch action and the re-shrink dialog — screenshots in
`docs/SCREENSHOTS.md`. Two guest limits were re-confirmed and are
documented rather than papered over: the guest IME remaps synthetic text
input, and a Spinner inside an `AlertDialog` dismisses the dialog instead
of opening its popup.

Release v1.3.0 ships **APKs + `SHA256SUMS.txt` only**. Screenshots moved
to `docs/SCREENSHOTS.md` in the repo, which keeps release pages small and
the evidence versioned with the code.

## 13. v1.3.1 — the "no frames" bug that survived a retry

v1.3.0 added a plain-CBR retry and the user reported the same failure
again. That is the useful kind of bug report: it says the *symptom* is
stable and the previous theory was incomplete. Reading the code with the
report in hand, the retry was almost certainly re-running the same broken
input path, because the two most likely causes live **before** encoder
tuning:

- **A gate on `bi.size`.** The decoder loop only fed the encoder when the
  output `BufferInfo.size > 0`. Some Image-mode decoders report size 0
  for perfectly valid output images, so every frame was dropped and the
  encoder legitimately produced nothing. The loop now trusts
  `getOutputImage()`: if an image exists, it is fed, whatever `size` says.
- **An assumed colour format.** The encoder was configured with
  `COLOR_FormatYUV420Flexible` unconditionally and `getInputImage()` was
  assumed to work. Now the format is negotiated from
  `getCapabilitiesForType(mime).colorFormats` (flexible → semi-planar →
  planar) and, if the encoder still refuses Image input, frames are
  written as contiguous I420/NV12 bytes into the input buffer instead.
- **A muxer that waited for a callback.** `INFO_OUTPUT_FORMAT_CHANGED`
  was the only way to start the muxer, so an encoder that emitted samples
  without that callback lost all of them. `drainEncoder` now starts the
  muxer from the first real sample (only when the output format already
  carries codec config, so the file stays decodable).

Because guessing is expensive on someone else's phone, the failure text
now carries the state that separates the two remaining shapes: encoder
name and mime, negotiated colour format, dimensions, bitrate, fps, pass,
frames decoded (`fed`), frames handed to the muxer (`out`), whether the
muxer started, whether the 90 s flush timed out, and output bytes. A new
`"decoder reached end of stream without a usable image"` error keeps the
decoder-side failure distinct from the encoder-side one.

The pure parts of that decision — colour-format preference, the
diagnostic string, and the retry contract (only the historic
`"encoder produced no frames"` prefix retries) — moved into
`EncoderDiagnostics.java` so the host JVM can test every branch. That is
how the suite went 38 → 49 checks without an Android device.

Honest status: the guest still dies in `media.extractor` before any
encoder exists, so v1.3.1 is compile-verified, host-tested where testable
and review-verified where it touches `android.media`. The next real
device report will include `fed=`/`out=`, which makes the remaining cause
unambiguous instead of a guess.

## 14. v1.4.0 — `fed=817, out=0`: when the diagnostics solve it

The v1.3.1 report came back with the numbers we asked for, and they were
unambiguous: `c2.qti.avc.encoder … fed=817 out=0 muxStarted=true` and the
HEVC twin `fed=2425 out=0`. The decoder handed over hundreds of frames,
the muxer started, and the encoder dequeued **zero** data samples — on
both codecs, on the rich pass and on the plain-CBR retry. Two encoder
chips failing identically under two tunings is not a tuning problem; it
is the input path. Both attempts negotiated flexible YUV Image input,
and on these Qualcomm C2 components that path is a black hole: buffers
are accepted, format-changed fires, nothing ever comes out, and EOS is
answered politely at flush.

The fix is therefore a ladder, not another retry: flexible-Image →
semi-planar byte-buffer (NV12) → planar byte-buffer (I420) → plain-CBR
variants, per codec, stopping at the first configuration that produces
frames. Devices where flexible already worked keep their exact current
behaviour (attempt 1); devices where it is broken pay for about 300 fed
frames — an early-abort threshold chosen because any healthy encoder
emits its first sample inside the first GOP — and move on. The ladder is
pure data (`EncoderDiagnostics.Attempt`), so its order, filtering by
advertised formats, and failure classification are host-tested.

Two smaller encoder hazards were fixed on the way: timestamps are forced
strictly monotonic before queueing (VFR/screen-recording sources that
repeat pts make some encoders drop frames silently), and an encoder
input Image without the expected planes now fails the attempt loudly
instead of queueing a blank image. The failure ledger entry also stopped
truncating at 160 characters — the user's paste had literally been cut
mid-diagnostic, which is how the attempt/counter fields were lost.

Around the fix, this release answers the rest of the report:
**an internal log viewer** (Logs tab; the app's own lines mirrored to a
file, copy/share/clear), **batch cancel** for the waiting list (visible
Select mode, Cancel shrink for a selection, Cancel all waiting, per-row
✕, and a running-batch guard that refuses a second queue instead of
dropping it), **typed custom dimensions** in presets (`720p` = height
with width derived from aspect, `854w`, `480h`, bare longest-side, or
exact `854x480`), and **full quality control** (CBR/VBR/CQ, user CRF
0–51 mapped onto the encoder's quality range, exact bitrate/fps,
keyframe interval, audio bitrate). The host suite grew 49 → 70 checks;
the guest remains a UI regression rig because it has no extractor, and
the docs say so.

## 15. v1.4.1 — why the bar ran twice

A fair question after 1.4.0: "the progress bar completes, then starts
again — for every file." Two mechanisms, both real. The obvious one is
the ladder itself: progress was reported from decoder timestamps, so
the silently-dead first attempt (flexible input on the reporter's
Qualcomm encoders) filled the bar while decoding into nothing, hit the
300-frame early abort, and the working NV12 attempt filled it again.
Progress was measuring *decoding*, not *encoding*. v1.4.1 gates progress
on the attempt having emitted a frame and labels each try
("trying encoder semi-planar-byte/rich (2/5)"), so the bar moves once —
when the attempt that will save the file is actually working. The
second mechanism was quieter: overlapping watched folders could queue
the same path twice, compressing the already-shrunk output as the
"next" job. Candidates are now deduped by path+size at scan merge and
again in the service.
The reporter's own 1.4.0 log then showed the remaining cost precisely:
every file paid attempt 1's 300-frame decode (~3–10 s) before attempt 2
(NV12 byte input) succeeded instantly — `muxer started` by frame 2, on
all seven files, both batches saved. So v1.4.1 also *learns*: the
configuration that produced frames is remembered per codec
(`SmoothPrefs.enc_pref_<mime>`) and moved to the front of the ladder
next time. On that phone, file two onward starts at NV12 — one progress
run, no wasted pass. The ladder still falls back through every other
configuration if the learned one ever stops working.

## 16. v1.5.0 — "is battery protection really implemented?"

Fair question, honest answer at the time: barely. Gentle mode existed,
a thermal check ran *between* files (and gave up after two minutes),
and a <15% battery check ran once at batch start. A single long encode
— exactly the job most likely to heat a phone and drain it — ran
unmonitored from first frame to last. v1.5.0 closes that properly:
a monitor thread samples battery level/temperature/health, thermal
status, process CPU time and RAM (own PSS + device free) every 15 s
during batches, logs one-line summaries plus batch-start/end drain and
average CPU, and drives a pause flag the transcoder honours between
frames — holding codec state, never cancelling. The decision logic is
pure (`PhoneGuard.pauseReason`): thermal SEVERE (MODERATE in Gentle),
battery >= 42°C, or unplugged below the user's threshold (default 15%).
Settings gained the master Guard switch + threshold slider (replacing
the old pause-when-hot switch), and the Logs tab gained a live
"Phone right now" card. The unscaled-copy fast path cuts CPU per frame
where output size equals source. Host suite 75 -> 84.
