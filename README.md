# Precorder-One (Android)

Android app for continuous ring-buffer recording in RAM.

- Recording starts immediately when the app opens.
- Trigger by button or optionally volume-down.
- On trigger, the latest 5 to 60 s of the ring buffer are saved as MP4, optionally with the running time and a
  slow-motion/time-lapse label burnt in.
- Beside each clip its original is kept; in the app's own gallery slow motion and time lapse can be set anew region
  by region, the clip cut, and the finished clip made again under a name of its own. Sound is slowed down or sped up
  with the pictures.
- The gallery shows the clips as a grid or as a list with their file names, and renames, shares and deletes them,
  several at once.
- Config for camera, FPS, torch, and storage location.

## Current status

Recording runs on Camera2 + MediaCodec, surface to surface; CameraX is only the fallback where that fails.
Depending on device vendor, additional tuning for color format/encoder may be needed.

The current release is on the [releases page](https://github.com/ShakieVan/Precorder-One/releases/latest). The notes
of every version are kept in `docs/release-notes/`, notes on 120/240 fps (German) in `docs/HIGHSPEED_NOTES.md`.

## Updates & releases

The app updates itself from GitHub releases (Einstellungen → App → Nach Updates suchen; automatic check once a day).
A release is picked up when it is tagged `vX.Y.Z` and has exactly one asset `PrecorderOne-X.Y.Z.apk`
signed with the release key from `key.properties`.

1. Raise `appVersion` in `app/build.gradle.kts` (the versionCode is derived from it) and merge into `main`.
2. Write release notes, e.g. `docs\release-notes\RELEASE_NOTES_V1.1.md`.
3. Run `scripts\release.ps1 -Notes docs\release-notes\RELEASE_NOTES_V1.1.md` (builds, tags, pushes and uploads the
   APK).

Keep the keystore and `key.properties` backed up. Without the same key, installed apps reject every update.

## Performance rule (mandatory)

- Live recording path must stay as lean as possible.
- Features that reduce capture FPS are removed or disabled by default.

## Capture architecture guardrail (mandatory)

- Primary live pipeline (all regular FPS) must use Camera2 surface-to-surface capture:
  - Camera -> Preview Surface + MediaCodec input Surface -> encoded ring buffer
- The encoded ring buffer (`EncodedFrameRingBuffer`) is one shared-memory block with a write pointer and a read lease
  for exports; each frame is copied exactly once (encoder output -> ring). Exports read from the ring without copying.
- Do not reintroduce `ImageAnalysis` + YUV copy on the live path.
- CameraX + `ImageAnalysis` is fallback-only for device compatibility/errors, not the default capture path.
- Any future feature (zoom, filters, overlays, analysis) must not add per-frame CPU pixel copies to the live capture loop.

## Timecode and speed label (export only)

- The timecode (`MM:SS:mmm`, recording time since the clip's first frame) is burnt in when a clip is saved, never
  while recording: `PrecorderEngine.exportFromCopy` writes the leased frames as a real-time copy (the original),
  releases the ring, and `TimecodeBurner` re-encodes that copy (decoder -> OpenGL -> encoder). Recording goes on
  without a hole meanwhile.
- What is burnt in is a `ClipOverlay`: the timecode in a corner of the user's choice (top left unless changed) and,
  for clips that do not play at the speed they were recorded at, a label "Zeitlupe 8×" / "Zeitraffer 2×" with a dot
  that blinks once per second of playback. The label takes the top right corner, or the top left one when the
  timecode is top right. Corners always mean the picture as it is shown: `FramePlacement` maps them into the stored
  frame by the clip's orientation hint.
- The burner's encoder is set up with a frame rate inside H.264 level 5.2 and a bit rate lowered by the same share
  (the pictures keep their bits and their real times): asked for level 6 (4032x2268 played at 60 fps), the Galaxy
  S10's encoder fails on the first picture.
- Do not move the timecode onto the live path (camera -> OpenGL -> encoder): it would cost capture FPS, and the clip's
  start is not known while a frame is recorded.
- Video timestamps from the encoder surface are CLOCK_MONOTONIC on every tested device, whatever the sensor reports;
  sound has to use the same clock (`PrecorderEngine.startAudio`).

## Originals, editor and sound (export only)

- With "Original mitspeichern" (on by default) a save writes two ordinary videos into the same folder:
  `yyMMdd_HHmm_Precorder.mp4`, the finished clip (slow motion or time lapse from start to end, overlay burnt in), and
  `yyMMdd_HHmm_Precorder_Original.mp4`, every picture at the speed it was recorded at, with its sound and nothing
  burnt in. `ClipNames` makes the names: a second clip of the same minute gets `_2`, an original always ends with
  `_Original` and a finished clip never does, whatever is typed when one is renamed. Clips of the first versions
  (`precorder_<millis>`) are still listed.
- "Ergebnis automatisch erzeugen" below it decides whether the finished clip is made right away. Without an original
  it is on and locked; switching the original on switches it off (only the original is saved, the editor makes the
  result), and from there it can be switched on again.
- Time lapse is a setting of its own (Aus, 2×, 4×) at every frame rate, and saved with an original like any clip.
  `PrecorderSettings.timeScale` is what a clip is played at: `1 / timeLapse`, or record fps over playback fps.
- An original is marked by a `uuid` box at the end of its file (`OriginalTag`) that carries its `ClipNotes` as JSON:
  record fps, the frame rate of the result, regions (`SlowRegion.factor` above 1 is slow motion, below 1 time
  lapse), cuts, the name of the clip made from it and the edit that clip shows. Other apps skip the box. Where a
  folder does not let the app write into the file, the notes go into the app's own files.
- The editor (`ClipActivity` on an original) changes nothing but these notes ("Speichern"). "Ergebnis speichern" asks
  for a file name (`ClipNameDialog`: the name used last, or one picked from the list of finished clips, which is then
  written over) and lets `ClipRenderer` make the finished clip. Nothing is ever cut out of an original. Both are in
  the menu behind the three dots, with the help; a dot at the menu and a word beside the buttons ("Geändert",
  "Ergebnis nicht aktuell", "Kein Ergebnis") say what there is to save.
- The editor has two layouts of the same views (`layout/activity_clip.xml`, `layout-land/activity_clip.xml`). Held in
  landscape, the picture takes the height of the screen, the timeline stands beside it (`TimelineView.vertical`: the
  clip from top to bottom, the two axes swapped while it is drawn and touched) and the two bars lie on the picture;
  while the clip plays they step aside, and what will be burnt in shows in their place. Turning the phone puts the
  other layout on the screen (`ClipActivity.showLayout`) without starting the activity over, so an edit and a
  rendering in progress stay. A picture that stands up gets the two bars on it in the upright layout as well
  (`ClipActivity.layBarsOnPicture`): with them above and below it, it would be left with two thirds of the screen's
  width.
- Two fingers pull the timeline open: the strip then shows a part of the clip (`TimelineWindow`, down to half a
  second), so a handle can be put to a single picture of a long clip. The fingers also move the strip along, as does
  a handle dragged to its end and the player that runs out of it; a line below the strip tells which part is in
  sight. `TimelinePictures` reads the pictures of the strip as it asks for them, exact ones where they lie closer
  together than the pictures a clip can be entered at.
- The wand in the editor proposes regions: `MotionFinder` decodes the original small and measures how much changes
  from picture to picture, `MotionRegions` picks the stretches in which clearly more moves than in the rest of the
  clip. Movement that fills most of a clip is its usual level and proposes nothing.
- Sound in slow motion and time lapse: `SlowSoundTrack` unpacks the original's AAC, `audio.SlowSoundRenderer`
  stretches or squeezes it (pitch kept: a phase vocoder in three ranges of pitches that lets bangs pass sharp and in
  place; or played slower and lower, faster and higher, like a tape) and packs it again. That takes about as long as
  burning the overlay in, so it runs on a thread of its own beside `TimecodeBurner`, and `ClipMuxer.copy` puts the
  two together.
- The AAC encoder and decoder together deliver sound late by their run-up (`SoundCodec.delaySamples`, measured on the
  phone, 2048 samples on a Galaxy S21). It is taken out wherever sound is written: a slow motion would multiply it.

## Tests

- `gradlew testDebugUnitTest`: ring buffer, timecode and overlay layout, speed plans, file names, the mark of an
  original, the search for movement, the part of a clip a timeline shows when it is pulled open, and the sound
  stretcher (pitch, place and sharpness of bangs, noise that must not
  repeat itself, slow motion and time lapse), on the PC.
- `gradlew connectedDebugAndroidTest` (set `ANDROID_SERIAL` to pick one phone): real codecs, the timecode burner, the
  settings screens, the editor, sound that has to stay with the pictures (`SlowSoundTrackTest`) and `LiveCaptureTest`,
  which records and saves clips with the real camera. The tests ask for the
  activities to be shown above the lock screen themselves, so a locked test phone is enough.
- `connectedDebugAndroidTest` uninstalls the app when it is done, and with it the app's settings. On a phone where
  the app is in use, build with `gradlew assembleDebug assembleDebugAndroidTest`, install both APKs with
  `adb install -r` and start the tests with `adb shell am instrument -w -e class <classes>
  com.precorderone.debug.test/androidx.test.runner.AndroidJUnitRunner`. The tests put the settings they change back
  (`KeptSettings`) and remove the clips they make.
