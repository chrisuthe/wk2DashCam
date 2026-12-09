# WK2 dash cam

A multi-camera dash cam and reverse view for FYT / SYU head units on the Unisoc
UIS7870, built and tested on a Jeep Grand Cherokee WK2.

Part of the [7870-Projects](https://github.com/chrisuthe/7870-Projects) hub, which
indexes the related head-unit work.

## What works

- Live preview of up to four Camera2 cameras, including the built-in analog input
  (camera `"12"`, the WK2's factory rear camera).
- A foreground service that records a segmented loop with the hardware encoder.
  Segments are fragmented MP4, so a power cut keeps the clip.
- A loop quota with oldest-first deletion, clip locking, and a cap of 3 to 12 hours of
  footage per camera, depending on the segment length.
- A floating reverse view that replaces the stock one.
- A settings screen for the recorder.
- Rotation of each camera's picture in quarter turns, for a camera mounted upside down or on its side.
- An optional date, time and GPS speed overlay, on the previews and burned into the recordings.
- Optional GPS drive data in each frame, in Tesla's format, so TeslaCam viewers can map the route.
- Upload of clips to a self-hosted server.
- An optional TeslaCam format, so the usual TeslaCam viewers open the clips as they are.

[SPEC.md](SPEC.md) has the full design and the milestones still open.

## Reverse view and SyuBridge

The reverse view is driven by
[SyuBridge](https://github.com/chrisuthe/fyt-vendor-dsp/tree/main/syubridge), an LSPosed
module that runs inside the vendor service `com.syu.ms` on a rooted unit:

- SyuBridge sends `com.chrisuthe.dashcam.REVERSE` when reverse gear changes.
- The dash cam answers `com.chrisuthe.syubridge.REVERSE_SHOWN` once its view has a
  picture. Without that answer SyuBridge puts the stock reverse view back.

Recording and live preview work without SyuBridge or root.

## Camera rotation

The **Cameras** settings turn each role's picture clockwise by 90°, 180° or 270°, in the
recordings, the previews and the reverse view. The video overlay stays upright.

180° shows on the next frame, recording or not. 90° and 270° change the picture's shape,
which a clip cannot do part-way: a camera that is recording keeps its picture as it is and
turns once recording stops.

## Video overlay

The **Video overlay** settings draw text over each camera's picture, in the corner chosen
under **Position**. It is burned into the recordings and shown on the app's live previews:

- **Date & time**: the head unit's local date and time.
- **Speed (GPS)**: road speed in mph or km/h. It reads `--` until GPS has a fix, and
  whenever the fix is more than a few seconds old.

Both are off by default and take effect straight away, including on a recording in
progress. The floating reverse view stays clean. TeslaCam viewers show the time from the
file names on their own.

Speed needs the location permission, which the settings screen asks for when it is turned
on. GPS runs whenever the speed is turned on and the app or a recording is running. For
recordings that start on boot, without the app being opened, set the app's
location permission to **Allow all the time** in Android's settings.

## TeslaCam format

**TeslaCam format** in the settings switches recording and upload to the folder layout
and file format that TeslaCam tools read ([teslacam-browser](https://github.com/BobStrogg/teslacam-browser),
[Sentry Studio](https://github.com/Sentry-Six/Sentry-Six),
[tesla_dashcam](https://github.com/ehendrix23/tesla_dashcam)). It applies the next time
recording starts.

```
<storage>/dvr/TeslaCam/
  RecentClips/2026-12-07/2026-12-07_15-37-00-front.mp4
  SavedClips/2026-12-07_15-41-12/{event.json, 2026-12-07_15-40-00-front.mp4, ...}
```

- Cameras are named `front`, `back`, `left_repeater` and `right_repeater`. Every camera
  of a segment carries the same stamp and rotates at the same moment, since the tools
  group cameras by it. A camera that starts mid-segment joins at the next boundary.
- A segment still records as fragmented MP4, in `.dashcam-recording/` beside `TeslaCam/`,
  so a power cut keeps it. When it closes it is rewritten as a standard MP4 and moved
  into the tree; a recording left behind by a power cut is finished on the next start.
- **Lock clip** saves the previous and the current segment of every camera into one
  event folder with an `event.json` and a `thumb.png`. The thumbnail is a 320 px still of
  the front camera at the moment of the lock, or of the next camera with a picture. The
  folder gets its `event.json` once the current segment has closed.
- The loop quota and the retention count delete whole segments, oldest first.
- Use H.264. H.265 clips play in Sentry Studio and tesla_dashcam but not everywhere.
- With **GPS data in clips** on, every H.264 frame carries the same drive data a Tesla
  writes: speed, latitude, longitude, heading and gear (R in reverse, otherwise D),
  in the SEI format [published by Tesla](https://github.com/teslamotors/dashcam).
  Viewers that read it ([Sentry Studio](https://sentry-six.com/sentry-studio/),
  [teslareplay](https://github.com/martyearthy/teslareplay), [TesClip](https://tesclip.com/))
  show the speed and map the route. Frames recorded without a GPS fix carry none, as on a
  Tesla. It needs the location permission and H.264, and applies the next time recording
  starts.
- A locked event's `event.json` gets `est_lat` and `est_lon` from the last GPS fix of the
  past two minutes, whenever there is one.
- Tesla's readers only look in the first `mdat`, so the drive data is only fully readable
  in the TeslaCam layout's finished clips.

The clip server mirrors the same tree under its `clips/TeslaCam` folder, so a viewer can
be pointed at that folder read-only.

## Clip server

The upload target is [dashcam-clip-server](https://github.com/chrisuthe/dashcam-clip-server),
a small Docker container that sits behind a TLS reverse proxy. Its README covers setup
and the upload protocol.

The app pushes closed clips to it in 4 MB chunks, locked clips first and then the
newest, and resumes a clip that was cut off. In the app's settings, set **Server URL**
and **Upload token** (the server's `DASHCAM_TOKEN`), then pick **Locked clips** or
**All clips** under **Upload to server**. Uploads run while the dash cam service is
alive, which is whenever it is recording, and by default only on an unmetered network.

## Build

With the Android SDK installed (`ANDROID_HOME`, default `~/Android/Sdk`):

```sh
./build.sh          # javac + d8 + aapt2, writes dashcam.apk signed with a local debug key
./gradlew test      # unit tests for the MP4 code, clip stores, segment clock, settings and uploader
```

The project also opens in Android Studio through the Gradle files.

## Notes from the truck

- The WK2 rear camera only has a picture with the engine running, and its real format
  is 720x480.
- The stock recorder `com.syu.doublecamera` holds camera `"12"` and outranks other
  apps; it has to be disabled for this app to use that camera.

## License

[MIT](LICENSE)
