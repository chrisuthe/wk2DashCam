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

[SPEC.md](SPEC.md) has the full design and the milestones still open.

## Reverse view and SyuBridge

The reverse view is driven by
[SyuBridge](https://github.com/chrisuthe/fyt-vendor-dsp/tree/main/syubridge), an LSPosed
module that runs inside the vendor service `com.syu.ms` on a rooted unit:

- SyuBridge sends `com.chrisuthe.dashcam.REVERSE` when reverse gear changes.
- The dash cam answers `com.chrisuthe.syubridge.REVERSE_SHOWN` once its view has a
  picture. Without that answer SyuBridge puts the stock reverse view back.

Recording and live preview work without SyuBridge or root.

## Build

With the Android SDK installed (`ANDROID_HOME`, default `~/Android/Sdk`):

```sh
./build.sh          # javac + d8 + aapt2, writes dashcam.apk signed with a local debug key
./gradlew test      # unit tests for the fMP4 writer, clip store and settings
```

The project also opens in Android Studio through the Gradle files.

## Notes from the truck

- The WK2 rear camera only has a picture with the engine running, and its real format
  is 720x480.
- The stock recorder `com.syu.doublecamera` holds camera `"12"` and outranks other
  apps; it has to be disabled for this app to use that camera.
