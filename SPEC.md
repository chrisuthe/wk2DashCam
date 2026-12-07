# Multi-Camera Dashcam & Reverse Overlay — Specification

Target platform: Rooted FYT UIS7870SC (`uis7870sc_2h10_nosec`, Android 13, Magisk v31.1 + Vector v2.2) in a 2014+ Jeep Grand Cherokee WK2.

## 1. Camera Inputs (1–4 Cameras)

- **Flexible Roles:** Support 1 to 4 simultaneous cameras assignable to **Front**, **Rear**, **Left**, **Right** (or Cabin/Hitch).
- **Mixed Hardware Sources (Android Camera2 API):**
  - Built-in `TP9963` video decoder inputs (e.g. OEM WK2 ParkView rear camera on public **Camera ID `"12"`**, continuously powered via ignition-switched fuse F66/F70).
  - Plug-and-play **USB UVC** cameras via `uvcvideo` + `android.hardware.camera.provider@2.4-external-service` (e.g. 4K Sony IMX415 front camera; requires a Magisk overlay on `/odm/etc/external_camera_config.xml` to raise the default `1920×1080 @ 30fps` cap to `3840×2160 @ 30fps`).
- **Per-Camera Settings:** Resolution/FPS, mirror/flip/rotation, enable/disable recording, optional OSD burn-in (timestamp, GPS speed).
- **Resilience:** Independent camera pipelines and USB hot-plug handling—if one USB camera disconnects or is absent, remaining cameras continue recording uninterrupted.

## 2. DVR / Loop Recording Duty

- **Background Foreground Service:** Auto-starts on boot/wake (`BOOT_COMPLETED`) and records continuously while driving with no UI required.
- **Hardware Encoding:** `MediaCodec` H.264/H.265 on the UIS7870 VPU for minimal CPU/heat.
- **Crash-Safe Segmented Storage:** 1 / 3 / 5-minute clips written as **fragmented MP4 (fMP4) or MKV** so sudden ignition loss never corrupts the in-progress segment.
- **Loop Quota Management:** Configurable storage directory (internal storage or dedicated USB drive) and max size cap; FIFO deletion of oldest unlocked segments.
- **Incident / Event Locking:** One-tap "Lock Clip" button (plus optional accelerometer/G-sensor shock trigger) moves current + previous segments into a protected `locked/` directory exempt from loop overwrite.

## 3. Reverse Overlay & Anytime Multi-Camera View

- **Zero-Drop Pipeline:** Dual-surface Camera2 sessions (or EGL surface tee) per camera so opening live view or shifting into Reverse **never** restarts a camera or drops DVR frames.
- **Reverse-Gear Overlay (`SYSTEM_ALERT_WINDOW`):**
  - Triggered via **[`SyuBridge`](https://github.com/chrisuthe/fyt-vendor-dsp/tree/main/syubridge)** (`com.chrisuthe.syubridge` inside `com.syu.ms`), which suppresses the stock FYT reverse UI so it never steals Camera ID `"12"`, and forwards Reverse ON/OFF events (and CANbus `0x4D` steering angle).
  - **Configurable Reverse Layouts:** Rear full-screen, Rear + Left/Right split, or 2×2 Quad view, plus optional post-reverse hold timer (e.g. 3–5s after leaving Reverse).
  - **Guidelines:** Optional dynamic steering-angle guidelines overlay, toggleable off for cameras with factory baked-in guidelines (WK2 ParkView).
- **Anytime Live View (Any Speed):** One-tap launcher icon / floating toggle / intent to display Rear, Front, or Multi-Cam view anytime while driving.
- **Future Trigger Hook:** Left/Right blind-spot camera overlay triggered by turn signals (via dual-CAN ESP32 or CANbus bridge).

## 4. Clip Review & System Hygiene

- **On-Device + Home Wi-Fi Access:** Simple in-app clip browser plus a lightweight local HTTP server (active on home Wi-Fi) for browsing and downloading clips from a laptop/phone without removing a USB drive.
- **FYT Coexistence:**
  - Disable `com.syu.doublecamera` (`persist.syu.doublecamera2.AutoRecord`) so Camera ID `"12"` is uncontested.
  - Prevent USB UVC camera microphones from hijacking Android's default hands-free/voice-assistant mic routing.

## 5. Milestones

1. **M1 — Camera Enumeration & Live Preview:** Minimal Kotlin/Android Camera2 app listing all public Camera2 IDs (highlighting Camera `"12"` + any attached USB UVC cameras), with 1–4 camera grid preview and per-camera role assignment.
2. **M2 — Background Loop DVR:** Persistent foreground service with hardware `MediaCodec` segmented fMP4/MKV loop recording, FIFO cleanup, and manual clip lock.
3. **M3 — Reverse Overlay & `SyuBridge` Hook:** `SYSTEM_ALERT_WINDOW` reverse overlay triggered by `SyuBridge` (suppressing stock FYT reverse takeover) + configurable layouts.
4. **M4 — 4K UVC Magisk Overlay & Home Wi-Fi Clip Server:** Magisk overlay for `/odm/etc/external_camera_config.xml` (4K30 UVC) + local HTTP clip browser on home Wi-Fi.
