# Screenshots

All Smooth screenshots live here in the repo — **release downloads contain
only the APKs and `SHA256SUMS.txt`**, never image assets. Every shot below
is a real frame captured from the shipped release APK running in the
PenguDroid headless guest (`pengux shot`), except the last block of
promo crops, which are cropped from those same frames.

<p align="center">
  <img src="../docs/promo/logo.png" width="140" alt="Smooth logo">
</p>

## v1.3.0 — named presets, dropdowns, History experiments

| Home — per-video mode dropdown | Per-video named preset (`◆ 720`) | Plan with the named preset |
|---|---|---|
| <img src="../test-evidence/v13-home.png" width="240"> | <img src="../test-evidence/v13-preset-per-video.png" width="240"> | <img src="../test-evidence/v13-plan-dialog.png" width="240"> |
| Waiting row carries its own **Mode** list. | A saved preset appears by name in the list and on the row. | The plan resolves the preset: `720 · 720p · 2.0 Mbps · ~2.0 MB`. |

| Folders — folder mode dropdown | Folder row-tap menu | Settings — saved presets |
|---|---|---|
| <img src="../test-evidence/v13-folders.png" width="240"> | <img src="../test-evidence/v13-folder-menu.png" width="240"> | <img src="../test-evidence/v13-settings-presets.png" width="240"> |
| Inline dropdown, `◆ 720`, per folder only. | Compress all here · Rescan · Change shrink mode · Stop watching. | Preset row: name, `Edit`, and the resolved cap/bitrate/codec. |

| Custom presets card | History — batch forget | History — re-shrink entry |
|---|---|---|
| <img src="../test-evidence/v13-custom-presets.png" width="240"> | <img src="../test-evidence/v13-history-batch.png" width="240"> | <img src="../test-evidence/v13-history-reshrink.png" width="240"> |
| New preset → name + cap/bitrate/codec/FPS dropdowns. | `Forget & re-offer all (N) — test presets`. | `Re-shrink with current preset…` on a FAILED entry. |

Notes on what these frames do and do not prove:

- The named preset is visible in three independent places (per-video row,
  per-folder row, plan dialog), and the guest prefs on disk show
  `custom_presets` / `PRESET:720` — so the dropdown → prefs → planner path
  is exercised end to end.
- The History entry is `FAILED` because the headless guest has no
  `media.extractor` service; the failure text (`extractor: Failed to
  instantiate extractor.`) is the guest limit, not an app bug. The
  batch-forget and re-shrink actions are still fully exercised.
- In-dialog dropdown popups cannot be opened by the guest's synthetic
  taps (the dialog dismisses instead); those are covered by code review +
  the host planner tests, not by a screenshot.

## v1.5.0 — phone-care monitor + guard

| Logs — Phone right now | Settings — Battery & heat guard |
|---|---|
| <img src="../test-evidence/v150-logs.png" width="240"> | <img src="../test-evidence/v150-settings.png" width="240"> |
| Battery/thermal/RAM/CPU card (guest shows its real unknowns). | Guard switch + “Pause unplugged below X%” slider. |

The guest has no battery sensors or extractor, so these are rendering
checks; guard decisions are host-tested (84 checks) and real readings
come from the phone itself.

## v1.4.1 — progress gating (regression frames)

| Home — v1.4.1 build | Logs after a compress attempt |
|---|---|
| <img src="../test-evidence/v141-home.png" width="240"> | <img src="../test-evidence/v141-logs.png" width="240"> |
| Same UI, version 1.4.1 (8). | Attempt-start lines recorded; guest extractor limit unchanged. |

Progress now only moves once the current encoder attempt emits frames
(see `PROJECT-JOURNEY.md` §15); the guest cannot show a moving bar
because it cannot encode, so these frames are a launch regression check.

## v1.4.0 — encoder ladder, internal log, batch cancel, typed presets

| Home — batch controls | Selection mode (two-row bar) | Internal log (Logs tab) |
|---|---|---|
| <img src="../test-evidence/v140-home.png" width="240"> | <img src="../test-evidence/v140-select.png" width="240"> | <img src="../test-evidence/v140-logs.png" width="240"> |
| **Select** + **Cancel all waiting** chips, per-row ✕. | Count/All/Done on row one, Compress/Cancel shrink on row two. | Attempt ladder lines + advertised formats, captured on-device. |

| Preset editor — custom size & CRF fields | Seeded CRF preset in Settings |
|---|---|
| <img src="../test-evidence/v140-preset-editor.png" width="240"> | <img src="../test-evidence/v140-preset-row.png" width="240"> |
| Type `720p`, `854w`, `1280` or `854x480`; CRF 0–51 for CQ mode. | `720p (height) · CRF 23 · keyframe 5s · audio 192k` loaded from prefs. |

The guest still cannot encode (no `media.extractor` service), so these
frames prove the UI/log/cancel paths, not a successful hardware encode.
The cancel-all flow was driven to completion in the guest (SKIPPED
ledger entry + log line); details in `TESTING.md`.

## v1.3.1 — encoder input fix (launch + regression frames)

| Home — v1.3.1 build | Plan dialog | History after a guest compress |
|---|---|---|
| <img src="../test-evidence/v131-home.png" width="240"> | <img src="../test-evidence/v131-plan-dialog.png" width="240"> | <img src="../test-evidence/v131-history.png" width="240"> |
| Same UI, version 1.3.1 (6). | Plan unchanged. | `0 compressed · 2 failed` — guest extractor limit. |

These frames are a **regression check**, not proof of the fix: the guest
still fails in `media.extractor` before any encoder is created, so the
changed encoder input path cannot run there. The v1.3.1 logic that can
be tested without a device (colour-format preference, diagnostic text,
retry contract) is covered by the 49 host checks in
`test-evidence/host-test.txt`; the `android.media` wiring is
review-verified and labelled that way in `TESTING.md`.

## v1.2.0 — audio re-encode, HEVC/VBR, auto-watch

<img src="../test-evidence/v12-settings.png" width="240">

Settings: auto-shrink switch, codec choice, battery & heat card.

## v1.1.0 — folder jobs, resolution presets, multi-select

| Multi-select | Folder mode | Settings (top) | Settings (battery & heat) | History |
|---|---|---|---|---|
| <img src="../test-evidence/v11-select.png" width="240"> | <img src="../test-evidence/v11-folders.png" width="240"> | <img src="../test-evidence/v11-settings.png" width="240"> | <img src="../test-evidence/v11-settings2.png" width="240"> | <img src="../test-evidence/v11-history.png" width="240"> |

## v1.0.1 — polish pass

| Home | Folders | History detail |
|---|---|---|
| <img src="../test-evidence/guest-v101-home.png" width="240"> | <img src="../test-evidence/guest-v101-folders.png" width="240"> | <img src="../test-evidence/guest-v101-history-detail.png" width="240"> |

## v1.0.0 — first shipped build

| Home | Detail | Folders | Settings |
|---|---|---|---|
| <img src="../test-evidence/guest-home.png" width="240"> | <img src="../test-evidence/guest-detail.png" width="240"> | <img src="../test-evidence/guest-folders.png" width="240"> | <img src="../test-evidence/guest-settings.png" width="240"> |

| UI pass — Home | UI pass — History |
|---|---|
| <img src="../test-evidence/ui-home.png" width="240"> | <img src="../test-evidence/ui-history.png" width="240"> |

## Promo crops

Used on the store listing and in the README history; cropped from the raw
frames above.

<p align="center">
  <img src="promo/promo-1-home.jpg" width="240" alt="Home — reclaim your storage">
  <img src="promo/promo-2-plan.jpg" width="240" alt="Know before you shrink">
  <img src="promo/promo-3-folders.jpg" width="240" alt="Watch the folders that fill up">
</p>

Raw frames: [`screenshots/`](screenshots/) · web-sized copies:
[`web-shots/`](web-shots/).
