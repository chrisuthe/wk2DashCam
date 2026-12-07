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
  event folder with an `event.json`. The folder gets its `event.json` once the current
  segment has closed.
- The loop quota and the retention count delete whole segments, oldest first.
- Use H.264. H.265 clips play in Sentry Studio and tesla_dashcam but not everywhere.
- Not written yet: GPS position in `event.json`, `thumb.png`, and the SEI telemetry
  that some viewers overlay. Clips recorded in the plain layout are left as they are.

The clip server mirrors the same tree under `clips/TeslaCam`, so a viewer can be pointed
at that folder read-only.

## Clip server

`server/` holds a small upload server (Python, standard library only) and its Docker
files. The app pushes closed clips to it in 4 MB chunks, locked clips first and then
the newest, and resumes a clip that was cut off.

```sh
cd server
mkdir clips                                 # must be writable by uid 1000
DASHCAM_TOKEN=$(openssl rand -hex 24) docker compose up -d --build
python3 -m unittest test_dashcam_server     # the server's own tests
```

- The container speaks plain HTTP on port 8080. Point a reverse proxy at it and let
  the proxy carry TLS; in Nginx Proxy Manager a proxy host to `<host>:8080` is enough.
- Every request except `/healthz` needs the token, so the app sends it with each chunk.
  Use the `https://` address anywhere outside the LAN.
- Clips land in `clips/loop` and `clips/locked`, or under `clips/TeslaCam` in the
  TeslaCam format. `DASHCAM_LOOP_QUOTA_GB` caps the loop folder and, separately,
  `TeslaCam/RecentClips`; locked clips and saved events are never deleted.
- `GET /clips` and `GET /files` with the token list what the server holds.

In the app's settings, set **Server URL** and **Upload token**, then pick **Locked
clips** or **All clips** under **Upload to server**. Uploads run while the dash cam
service is alive, which is whenever it is recording, and by default only on an
unmetered network.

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
