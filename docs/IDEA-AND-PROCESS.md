# Idea & process — how Smooth came to be

## The problem

Phones fill up with videos nobody asked to keep at full size: Instagram
reels saved at 1080p, camera exports, screen recordings, forwarded clips.
The big files sit in `Download`, `Movies`, `DCIM` — hundreds of megabytes
each — while the user keeps re-downloading smaller-phone-hostile copies
to share them. Cloud compressors cost privacy (videos leave the phone),
accounts and money. Desktop ffmpeg exists, but only on a desk.

The job-to-be-done: **"notice the large videos in the folders I choose,
shrink them in the background, replace the originals (or not, my choice),
do it later if now is a bad time, and never lose track of what changed —
including what I deleted."**

## The research findings that made it possible

- **Android ships the whole pipeline**: `MediaExtractor` (demux),
  `MediaCodec` (hardware decode/encode on real devices),
  `MediaMuxer` (MP4 out). No bundled ffmpeg, no native code, no
  dependencies — the APK is framework-only.
- **The demux-free metadata problem is solvable in pure Java**: MP4/MOV
  headers (`mvhd`/`mdhd` durations, `tkhd` dimensions+rotation matrix,
  `stsd` codec tags) carry everything needed to *plan* a shrink (target
  dims/bitrate) before touching a codec — and to show the user a believable
  estimate on the candidate row. `mdat` is skipped with seeks.
- **SAF without AndroidX**: `DocumentsContract` (framework) covers the
  whole picked-folder lifecycle — list children, copy out, create/write,
  delete — for any folder including SD cards, with persistable grants.
- **CleanVoice's hard-won lessons** (see PROJECT-JOURNEY section 2):
  cheapest-test-first, pure-Java engine classes, guarded notifications,
  prove-downstream verification, honest headless limits. Smooth reuses
  all five; its own spike added two new guest facts (no extractor
  service; sync soft-encoder silent) that shape what "guest-verified"
  can mean for a transcoder.

## Architecture decisions (and why)

```
Folders (presets / SAF picker / watch)
        │  ScanEngine: walk, filter ≥ minSize, sort by size
        ▼
VideoProbe (pure Java MP4 walker) ──► CompressPlanner (4 modes)
        │                                   │ plan: dims, vbitrate, ~size
        ▼                                   ▼
Ledger knows? ──yes──► suppressed      CompressService (fg, dataSync)
        │ no                             │  SAF: copy to temp ─┐
        ▼                                ▼                     │
Home "Waiting to shrink"        Transcoder (extractor→decode→scale→encode→mux,
        │                        AAC copy via 2nd extractor)
        ▼                                   │
Detail dialog (probe+plan)        write back: replace in place (staged
                                  rename / createDocument+delete old)
                                          │
                                          ▼
                              Ledger entry (COMPRESSED/FAILED/…)
                                          │
                              History (filters, delete→tombstone, forget)
```

- **Pure-Java core, Android shell.** `VideoProbe`, `ScanEngine`,
  `Ledger`, `CompressPlanner`, `FolderEntry` have no Android imports and
  run 29 host JVM checks. The Android classes (`Transcoder`,
  `SafFolders`, `CompressService`, `MainActivity`) stay thin.
- **Plan before transcode.** The planner runs at scan time (probe only),
  so rows show “→ ~3.0 MB (−49%)” before anything is touched. The
  transcoder re-fits dims from the real extractor format (never upscale,
  even dims), so unknown-probe containers (mkv/webm) still work.
- **Ledger as suppression + memory.** One escaped-TSV file, atomic
  rename saves. A candidate is suppressed when the ledger knows its
  path+size (compressed/skipped/failed) or when it *is* a compressed
  output. Deleting a file from History writes a `DELETED` tombstone:
  the record outlives the file, per the original ask (“remembers what
  deleted”). Tombstones deliberately do **not** suppress future scans —
  re-downloading the same name resurfaces it.
- **Replace safely.** Filesystem: transcode to temp, copy to a staged
  sibling, atomic rename over the original. SAF: write the new document
  first, delete the old one only after the write succeeds. Keep-original
  mode writes `name_smooth.mp4` instead and touches nothing else.
- **Sequential codec loop.** Feed one demuxed sample → drain one decoded
  `Image` → scale into the encoder (draining encoder output while
  waiting for input buffers) → pump AAC samples whose PTS ≤ frame PTS.
  This is the loop shape the guest spike proved (and the shape real
  `MediaCodec` examples converge on); it also yields the live
  progress/ETA shown in UI + notification.
- **Audio: copy AAC, drop the rest (v1).** Instagram/camera MP4s are AAC;
  copying is lossless and cheap. Non-AAC is dropped with the limitation
  documented rather than half-implemented re-encode shipped unverified.
- **Rotation as hint.** Pixels are scaled in stored orientation; the
  tkhd/extractor rotation becomes `MediaMuxer.setOrientationHint`, which
  players honor — no pixel rotation cost.
- **Foreground service + static state.** `CompressService` owns the
  queue; the Activity polls static volatile state on a 400 ms ticker
  (progress strip + finish-transition refresh). No broadcasts to leak,
  no Activity-held executor to die with the screen. Notification calls
  are all guarded (CleanVoice v1.2 binder-less NPE lesson).
- **No INTERNET permission, by construction.** Nothing in the app can
  phone home; the manifest simply lacks the permission.

## UI design system (the "really good UI" plan)

Built programmatically (Views, no layout XML) so metrics stay in code —
one `MainActivity` with small builders (`card()`, `pillButton()`,
`chip()`, `sectionHead()`), the same approach CleanVoice converged on.

Tokens: background `#EEF4F7`; ink `#10222E`; muted `#5C7180`; accent
`#0E7490`; deep accent `#083F52`; hero gradient `#1198B8→#0E7490→#083F52`
(315°); saved-green `#12805C`; error `#B42318`; amber `#B45309`; line
`#DCE7EC`; chip bg `#E3F1F6`. Cards: white, 20dp corners, 1dp line
border, 16dp padding; rows 10dp apart. Type: 21sp app title, 17sp section
heads, 15–16sp row titles, 13.5sp body, 12–12.5sp meta — `sans-serif-medium`
for emphasis. Pill CTAs 28dp radius with centered icon+label groups
(never compound drawables — CleanVoice's stranded-icon bug). Touch
targets ≥40dp (quick-compress 40dp circles, tab items full-width).

Screens:

- **Home** — brand bar; status pill (“● Watching n folders · auto-scan
  on”); hero card (kicker, huge saved total, CTA row Scan now / Shrink
  all (n)); *Waiting to shrink* list (gradient play-thumb, name, meta,
  green plan line, quick-shrink circle button); last-scan line. Empty
  states for no-folders and all-tidy.
- **Folders** — how-it-works card; folder cards (icon tile, label, path,
  “2 large · 11.7 MB”, delete); preset chips with added-state; primary
  picker CTA; permission note.
- **History** — total-saved summary; filter chips (All/Compressed/
  Failed/Skipped/Deleted); status-colored chips; detail dialog with
  Delete-file (→ tombstone) / Forget-entry.
- **Settings** — radio-card presets with conditional seekbars
  (percent/target/min-size), mirror switches for replace-vs-keep,
  auto-scan, charging-only; folder-access card (picker + all-files
  settings deep link); about + clear-history.

Every screen was screenshot-verified in the guest and iterated once
(pill wrap, meta truncation) before the promo round.

## Process — what actually happened, hurdle by hurdle

1. **Read the templates first**: cloned CleanVoice (docs, TESTING,
   build files, CI) and PenguDroid-FastTest (skill, guides, scripts);
   noted the kit's runtime-prep script gap and the `erofs-utils` need
   before they bit.
2. **Probed the guest's media stack with a spike app** (three
   iterations, PROJECT-JOURNEY section 3): extractor service dead,
   decoder real, encoder silent in sync mode. This decided both the
   engine loop shape and the honest verification ceiling.
3. **Built the pure-Java core + host tests first** (29 checks). Two real
   bugs found and fixed here: the empty-`free`-box parse abort, and the
   ffmpeg rotation-metadata no-op (fixture now byte-patched).
4. **Built the Android shell**: programmatic UI, SAF via
   DocumentsContract, foreground service, ledger wiring. AAPT attr and
   pill-wrap nits fixed against guest screenshots.
5. **Tested the shipped release APK headlessly**: triage (6–18 ms),
   boot + OCR proof strings, host-seeded second file, label-tap flow
   through detail → compress → service → FAILED ledger entry (guest
   extractor limit), all tabs, `pd-fastreport` ladder (MCP smoke 7/9
   with payload-correct assertion mismatches, recorded honestly).
6. **Promo round**: clean guest captures → 540px JPEG raws → Pillow
   promos + social card → README triptych.

## Results

- APKs: 6,186,781 B each ABI (arm64-v8a ≡ x86_64; no native libs), of
  which the bundled demo clip is 6,130,607 B — the app itself is ~56 KB
  of DEX+resources after R8.
- Host engine: 29/29 checks (probe accuracy vs ffmpeg ground truth,
  ledger/planner math).
- Guest numbers: triage ≤18 ms · agent ping median 13.9 ms · first frame
  agent-controlled in ~2 s of polling · full flow (seed→scan→detail→
  compress→ledger) proven by downstream files.
- Demo estimate accuracy: planner predicts ~3.0 MB (−49%) for the
  bundled 5.8 MB/720p clip under Balanced — the same math the host tests
  assert (est 3.0 MB).

## Limitations & future work

- **Non-AAC audio is dropped** in v1 (documented in-app via README;
  audio re-encode is the natural v1.1: decode→AAC-encode interleaved in
  the same loop).
- **Output is always H.264** (HEVC sources re-encode; smaller HEVC
  output is a mode-flag away once encoder probing is device-verified).
- **Guest-proven ≠ device-proven**: transcode bytes, SAF write-back,
  preset permissions, notifications on real hardware await a phone.
- **Scanning is pull-based** (launch + manual). A MediaStore
  `ContentObserver` would make it truly automatic; deliberate v1 scope.
- Release builds here are signed with the debug key for testing; use an
  upload key for store distribution.

## v1.3.0 design notes — presets, lists, and honest failure

**Why a preset is a mode string, not a new enum.** Users create presets at
runtime, but five separate places already answer "which mode?": the global
setting, a folder's `m`, a per-video override, the notification job, and
the planner. Adding a parallel preset channel would have meant touching
all five. Instead `PRESET:<name>` is just another mode string, resolved in
one place (`SmoothPrefs.planForCandidate`). The dropdowns are then a pure
view concern: labels in, mode string out.

**Precedence is explicit.** Per-video override beats folder mode beats
global mode. This is the only ordering that lets "this one video, this one
folder, everything else" coexist without a settings matrix, and it is
what makes the History "test presets" loop meaningful: you can try a
preset on one file, then on a folder, then globally.

**Dropdowns, not dialogs, for mode.** A Spinner keeps the current value
visible on the row and opens the full list in one tap; a dialog costs a
tap and hides context. The trade-off is that Spinners are awkward to
automate in a headless guest (a tap inside an `AlertDialog` dismisses it),
so in-dialog dropdowns are the one part of the UI verified by review
rather than by screenshot — documented in `TESTING.md` instead of hidden.

**Forget keeps tombstones.** "Forget & re-offer all" must not resurrect
files the user deleted. `forgetShrinkResults()` therefore drops only
non-`DELETED` entries; the tombstone is the promise that Smooth will not
re-offer a file you removed on purpose.

**Retry once, on one exact message.** A blanket retry hides real bugs and
turns a fast failure into a slow one. The encoder fallback triggers only
on `"encoder produced no frames"`, runs exactly one plain-CBR pass, and
re-raises anything else. If the second pass also yields zero frames, the
job fails with the original message so the ledger tells the truth.

**No images in releases.** Screenshots are evidence, not payload. They
belong next to the code that produced them, so they live in
`docs/SCREENSHOTS.md` and `test-evidence/`, and release assets stay
APKs + checksums.

## v1.3.1 design notes — debug before tuning

When a retry does not change a symptom, the retry is not the fix: it is
evidence that the failure happens earlier than assumed. The v1.3.0 retry
changed encoder *tuning*; the report came back identical, so v1.3.1 went
after the *input path* instead.

**Three rules that shaped this version.**

1. **Trust the image, not the metadata.** `BufferInfo.size` is advisory
   on some decoders; a decoded `Image` is not. Feed the encoder whenever
   an image exists.
2. **Ask the codec, don't assume.** Encoder input colour format comes
   from `getCapabilitiesForType(mime).colorFormats`, with a byte-buffer
   I420/NV12 writer when `getInputImage()` is null.
3. **Never lose a frame to a missing callback.** If
   `INFO_OUTPUT_FORMAT_CHANGED` never arrives, start the muxer from the
   first sample whose format already has codec config.

**Make the next report conclusive.** The failure string keeps its
historic `"encoder produced no frames"` prefix (so the one-shot retry
still matches) and appends encoder name/mime, colour format, dimensions,
bitrate, fps, pass, `fed=`, `out=`, `muxStarted=`, `flushTimedOut=` and
output bytes. Decoder-side failures get their own message so they are
never confused with encoder silence.

**Test the decision, not the device.** The pure logic — colour-format
preference, diagnostic formatting, retry predicate — lives in
`EncoderDiagnostics.java`, outside `android.*`, and is covered by 11 new
host checks (38 → 49). The `android.media` wiring is review-verified and
said to be so; the guest still cannot reach an encoder.

## v1.4.0 design notes — climb the ladder, log everything

**When the symptom survives a retry, change the axis, not the knob.**
v1.3.0 retried different encoder *tuning*; the identical failure on
v1.3.1 said the fault was in the encoder *input path*. v1.4.0 therefore
walks a ladder of input configurations — flexible Image, NV12 byte
buffer, I420 byte buffer, plain variants — and keeps whichever produces
frames on the actual device. First-attempt behaviour on healthy devices
is unchanged; broken paths are abandoned after 300 silent fed frames
instead of a whole file decode.

**Diagnostics are a feature, shipped in the UI.** The v1.3.1 numbers
(`fed=817, out=0, muxStarted=true`) ended the guessing in one report.
v1.4.0 completes that arc: every attempt, advertised format list and
counter lands in an internal log (Logs tab, copy/share, persisted to a
file), History errors are no longer truncated mid-diagnostic, and the
failure string carries the attempt label plus raw encoder counters.

**Cancellation is a first-class batch operation.** Waiting videos can be
selected visibly (not only by long-press), cancelled in batch or all at
once, or removed one by one; cancelling means "skip from now on" with an
explicit, reversible History path back. A running batch can be cancelled
as a batch, and queueing a second batch while one runs is refused
loudly instead of being dropped by the service.

**Custom means typed, not just picked.** Preset dimensions accept
`720p` (height, width derived), `854w`, `480h`, longest-side, and exact
`WxH`; quality accepts a real CRF (0–51) mapped onto each encoder's CQ
range, CBR/VBR selection, exact bitrate/fps, GOP interval and audio
bitrate. Old presets load with every new field at its auto default, so
upgrading never invalidates a saved combination.

## Credits

Development method and docs/testing patterns: [`ampl0/cleanvoice`](https://github.com/ampl0/cleanvoice)
(Apache-2.0). Headless testing: [`ampl0/pengudroid-fasttest`](https://github.com/ampl0/pengudroid-fasttest)
(PenguDroid engine, Apache-2.0). Demo/test video: generated locally with
ffmpeg `testsrc2` + sine tone (no third-party content). Everything else
in this repo: Apache-2.0 (see `LICENSE`).
