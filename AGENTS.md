# Working in this repo

A multi-camera dash cam and reverse view for a rooted FYT UIS7870 head unit (Android 13)
in a Jeep WK2. Plain Java on the Android SDK, no libraries. [README.md](README.md) says
what works today; [SPEC.md](SPEC.md) is the design and the milestones still open.

## Build and test

```sh
./build.sh                                  # javac + d8 + aapt2, writes dashcam.apk
./gradlew assembleDebug testDebugUnitTest   # what CI runs on every pull request
```

Both builds have to keep working. `build.sh` compiles everything under `src/` except
`src/test/` against `android.jar` alone, so:

- No resources. There is no `res/` and no `R`; every screen is built in code.
- No runtime dependencies. The `dependencies` block in `build.gradle` is for tests only.

Run both commands before calling a change done, and say which of them ran.

## What cannot be tested here

Cameras, the hardware encoder, GL drawing, the overlay window and SyuBridge only exist
on the head unit. A change in those areas is unverified until it runs in the truck, and
the pull request has to say so, along with what to look at on the first run.

To keep that area small, put logic in classes that run off the device and leave only
the Android calls behind. `SegmentClock`, `ClipStore`, `TeslaCamStore`, `Mp4Finalizer`,
`FragmentedMp4Writer` and `ClipUploader` are the pattern: plain Java, each with a test
in `src/test/java`. Tests that need Android classes run under Robolectric.

## Layout

All app code is in `src/com/chrisuthe/dashcam/`:

| Area | Classes |
|---|---|
| Screens | `MainActivity`, `SettingsActivity`, `CameraSlotView` |
| Service | `DashcamService` (foreground, owns everything below), `BootReceiver` |
| Cameras | `CameraPipeline` (one per camera), `FrameTee` (camera to encoder and previews), `CameraInfoModel` |
| Recording | `SegmentRecorder`, `SegmentClock`, `RecordingSession`, `FragmentedMp4Writer`, `Mp4Finalizer` |
| Storage | `ClipStore` (plain `loop/` and `locked/`), `TeslaCamStore` (TeslaCam tree) |
| Upload | `UploadWorker`, `ClipUploader` |
| Reverse view | `ReverseOverlay`, `ReverseReceiver` |
| Settings | `DvrSettings` (the stored values), `SettingsActivity` (the rows) |

The upload server is a separate repo,
[dashcam-clip-server](https://github.com/chrisuthe/dashcam-clip-server). A change to the
upload protocol has to land in both, and `ClipUploaderTest` has its own stand-in server
to update.

## Rules that are easy to break

- **Recording comes first.** Opening a preview, showing the reverse view or a failing
  extra must never restart a camera or drop encoder frames. The camera has one output
  surface, the `FrameTee`; add consumers there, never to the capture session.
- **Stay on the right thread.** Camera work runs on the `WK2DashcamCam` handler, encoder
  output and file writes on `WK2DashcamEnc`, each tee's GL on its own
  `WK2DashcamGl-<camera>` thread, uploads on `WK2DashcamUp`. Cross over by posting, as
  the existing code does.
- **Clips survive a power cut.** The ignition can drop at any moment. Recordings are
  fragmented MP4 flushed per fragment, and anything half-written is recovered or
  discarded on the next start. Keep new on-disk state to that standard.
- **A clip in the store is complete.** Recording and partial files stay out of the
  folders the uploader and viewers read until they are closed.
- **Retention counts whole clips**, not wall-clock age, so a long stop never deletes
  footage. Locked clips and saved events are never pruned.
- **Recording settings apply at the next start.** A `RecordingSession` fixes them for
  one press of record.
- **Adding a setting:** value and key in `DvrSettings`, row and caption in
  `SettingsActivity`, a test in `DvrSettingsTest`.

## Writing

- Comments are short and say why, not what. No narration of the change.
- Commit subjects are short, lower case, imperative: `add a TeslaCam format for recording`.
  A body only when the reason is not obvious from the diff.
- Commits, pull requests and comments carry no AI attribution and no co-author trailers.
- Keep `README.md` true: it lists what works, and anything not yet run in the truck is
  described as such. Update it in the same pull request as the feature.
- Work on a branch and open a pull request; `main` only moves by merge.

## Never commit

This repo is public. Keep out of it: vendor APKs or decompiled vendor code, device dumps
and backups, device identifiers (serials, IMEI, IMSI, ICCID), raw kernel or modem logs,
and secrets (upload tokens, server URLs that are not examples, keystores, `.env`,
`local.properties`).

## The wider project

This is one of the [7870-Projects](https://github.com/chrisuthe/7870-Projects). When
the app's status or scope changes, update its entry in that repo's `projects.yaml` and
its row in `ACTIVITY.md`.
