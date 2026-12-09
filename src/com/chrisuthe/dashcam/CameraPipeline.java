package com.chrisuthe.dashcam;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Consumer;

/**
 * One role's camera, owned by the service. The camera stays open while any preview is
 * attached or recording is on. It streams into a FrameTee, so previews and the recorder
 * come and go without touching the capture session. All state lives on the camera thread.
 */
final class CameraPipeline {
    private static final String TAG = "WK2Dashcam";
    private static final long REOPEN_BACKOFF_MS = 3000;
    private static final long ENCODER_BACKOFF_MS = 5000;
    // The video decoder pads the left of its 720-wide analog picture with 20 black pixels.
    private static final float ANALOG_CROP_LEFT = 20f / 720f;
    // The built-in inputs are standard-definition video, shown at 4:3 whatever their pixel grid.
    private static final float ANALOG_DISPLAY_ASPECT = 4f / 3f;

    interface Listener {
        /** status is null while frames are flowing. */
        void onPipelineState(String status, String detail, boolean recording);
    }

    private final CameraInfoModel.Role role;
    private final CameraManager cameraManager;
    private final Handler cam;
    private final Handler enc;
    private final Runnable reconcileTask = this::reconcile;

    private String cameraId;
    // The activity and the reverse overlay can each show the same camera at once.
    private final Set<SurfaceTexture> previews = new LinkedHashSet<>();
    private final Set<SurfaceTexture> teePreviews = new LinkedHashSet<>();
    // Previews that show the bare picture, as the reverse view does.
    private final Set<SurfaceTexture> plainPreviews = new HashSet<>();
    // The video overlay as last set: stampOn says whether there is one at all.
    private boolean stampOn;
    private boolean stampTime;
    private int stampSpeed;
    private int stampPosition;
    private VideoStamp.SpeedReader stampSpeedReader;
    // Degrees the picture is turned clockwise, for a camera mounted on its side or upside down.
    private int rotation;
    // What the settings ask for; rotation lags it while a recorder holds the other shape.
    private int wantedRotation;
    private boolean recordWanted;
    private RecordingSession session;

    private CameraDevice device;
    private boolean opening;
    private Size size;
    private boolean external;
    private FrameTee tee;
    private SegmentRecorder recorder;
    // Measured by the tee; the recorder waits for it so the encoder is told the real rate.
    private int frameRate;
    // The truck cuts the rear camera's power at speed; recording pauses until the picture is back.
    private boolean signalLost;
    private long reopenNotBefore;
    private long encoderNotBefore;

    private final List<Listener> listeners = new ArrayList<>();
    private String status;

    CameraPipeline(CameraInfoModel.Role role, CameraManager cameraManager, Handler cam, Handler enc) {
        this.role = role;
        this.cameraManager = cameraManager;
        this.cam = cam;
        this.enc = enc;
    }

    void addListener(Listener l) {
        cam.post(() -> {
            if (!listeners.contains(l)) listeners.add(l);
            publish(status);
        });
    }

    void removeListener(Listener l) {
        cam.post(() -> listeners.remove(l));
    }

    /** Re-applying the same id retries a camera that failed to open. */
    void setCameraId(String id) {
        cam.post(() -> {
            boolean same = id == null ? cameraId == null : id.equals(cameraId);
            if (!same) {
                closeDevice();
                cameraId = id;
                reopenNotBefore = 0;
            }
            reconcile();
        });
    }

    /** Retries a failed open straight away, skipping the usual backoff. */
    void retryNow() {
        cam.post(() -> {
            reopenNotBefore = 0;
            reconcile();
        });
    }

    /** stamped previews show the video overlay; the rest show the bare picture. */
    void attachPreview(SurfaceTexture tex, boolean stamped) {
        cam.post(() -> {
            if (!stamped) plainPreviews.add(tex);
            previews.add(tex);
            reconcile();
        });
    }

    /**
     * What to draw over this camera's recording and stamped previews. Takes effect on the
     * next frame, recording or not. speed may be null when the speed is not shown.
     */
    void setOverlay(DvrSettings s, VideoStamp.SpeedReader speed) {
        cam.post(() -> {
            boolean on = s.stampTime || s.stampSpeed != VideoStamp.SPEED_OFF;
            // Called on every refresh; rebuilding the tee's textures is only worth it for a change.
            if (on == stampOn && s.stampTime == stampTime && s.stampSpeed == stampSpeed
                    && s.stampPosition == stampPosition && speed == stampSpeedReader) {
                return;
            }
            stampOn = on;
            stampTime = s.stampTime;
            stampSpeed = s.stampSpeed;
            stampPosition = s.stampPosition;
            stampSpeedReader = speed;
            if (tee != null) applyOverlay();
        });
    }

    /**
     * Turns the picture clockwise by 0, 90, 180 or 270 degrees, in the recording and on every
     * preview. Going to or from a quarter turn changes the picture's shape, which a running
     * recorder is sized for, so that waits until the recorder is gone.
     */
    void setRotation(int degrees) {
        cam.post(() -> {
            wantedRotation = degrees;
            applyRotation();
        });
    }

    private void applyRotation() {
        if (wantedRotation == rotation) return;
        if (recorder != null && sideways(wantedRotation) != sideways(rotation)) return;
        rotation = wantedRotation;
        if (tee == null) return;
        tee.setRotation(rotation);
        applyOverlay();
    }

    private static boolean sideways(int degrees) {
        return degrees % 180 != 0;
    }

    /** The picture's real width over height, after rotation. Analog differs from its pixel grid. */
    private float displayAspect() {
        float aspect = external ? (float) size.getWidth() / size.getHeight() : ANALOG_DISPLAY_ASPECT;
        return sideways(rotation) ? 1f / aspect : aspect;
    }

    /** A still of the current picture for an event's thumbnail; done gets null without one. */
    void snapshot(int width, Consumer<Bitmap> done) {
        cam.post(() -> {
            if (tee == null || signalLost) {
                done.accept(null);
                return;
            }
            tee.snapshot(width, displayAspect(), done);
        });
    }

    private void applyOverlay() {
        tee.setStamp(stampOn
            ? new VideoStamp(stampPosition, displayAspect(), TimeZone.getDefault(), stampTime, stampSpeed,
                stampSpeedReader)
            : null);
    }

    /** after runs once nothing draws into tex any more, so it is safe to release. */
    void detachPreview(SurfaceTexture tex, Runnable after) {
        cam.post(() -> {
            previews.remove(tex);
            plainPreviews.remove(tex);
            if (tee != null && teePreviews.remove(tex)) {
                tee.removePreview(tex, after);
            } else if (after != null) {
                after.run();
            }
            reconcile();
        });
    }

    void setRecording(boolean on, RecordingSession session) {
        cam.post(() -> {
            recordWanted = on;
            this.session = session;
            encoderNotBefore = 0;
            reconcile();
        });
    }

    void lockClip() {
        cam.post(() -> {
            if (recorder != null) recorder.lockCurrent();
        });
    }

    /** Camera thread only: tears everything down synchronously for service shutdown. */
    void releaseNow() {
        cam.removeCallbacks(reconcileTask);
        cameraId = null;
        recordWanted = false;
        previews.clear();
        plainPreviews.clear();
        listeners.clear();
        closeDevice();
    }

    private void reconcile() {
        cam.removeCallbacks(reconcileTask);
        long now = SystemClock.uptimeMillis();
        boolean canRecord = recordWanted && now >= encoderNotBefore;
        if (recordWanted && !canRecord) cam.postDelayed(reconcileTask, encoderNotBefore - now);

        if (cameraId == null || (previews.isEmpty() && !canRecord)) {
            closeDevice();
            if (cameraId == null) publish("UNASSIGNED\nTap " + role.label + " badge to assign");
            return;
        }

        if (device == null) {
            if (opening) return;
            if (now < reopenNotBefore) {
                cam.postDelayed(reconcileTask, reopenNotBefore - now);
                return;
            }
            open();
            return;
        }

        if (canRecord && recorder == null && frameRate > 0 && !signalLost) startRecorder();
        if ((!recordWanted || signalLost) && recorder != null) retireRecorder();
        // Stay open while a recorder is running or still due to start.
        boolean recordPending = recordWanted && SystemClock.uptimeMillis() >= encoderNotBefore;
        if (previews.isEmpty() && recorder == null && !recordPending) {
            closeDevice();
            return;
        }
        for (SurfaceTexture tex : previews) {
            if (teePreviews.add(tex)) tee.addPreview(tex, !plainPreviews.contains(tex));
        }
        publish(status);
    }

    private void open() {
        final String targetId = cameraId;
        opening = true;
        publish("Opening CAM " + targetId + "...");
        try {
            CameraCharacteristics cc = cameraManager.getCameraCharacteristics(targetId);
            Integer lf = cc.get(CameraCharacteristics.LENS_FACING);
            boolean ext = lf != null && lf == CameraCharacteristics.LENS_FACING_EXTERNAL;
            external = ext;
            size = CameraInfoModel.pickBestPreviewSize(
                cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP), ext);
            Log.i(TAG, role.label + " openCamera(" + targetId + ") size=" + size);
            // The Executor overload (API 28) is what gets past FYT's openCamera whitelist.
            cameraManager.openCamera(targetId, cam::post, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    opening = false;
                    if (!targetId.equals(cameraId)) {
                        camera.close();
                        reconcile();
                        return;
                    }
                    Log.i(TAG, role.label + " onOpened CAM " + targetId);
                    device = camera;
                    try {
                        float crop = !external && size.getWidth() == 720 ? ANALOG_CROP_LEFT : 0f;
                        tee = new FrameTee(role.label, size, crop, () -> cam.post(() -> {
                            if (device != camera) return;
                            Log.i(TAG, role.label + " first frame from CAM " + targetId);
                            publish(null);
                        }), fps -> cam.post(() -> {
                            if (device != camera) return;
                            frameRate = fps;
                            reconcile();
                        }), live -> cam.post(() -> {
                            if (device != camera) return;
                            signalLost = !live;
                            status = live ? null : "Camera off\nNo video from CAM " + targetId;
                            reconcile();
                        }));
                        tee.setRotation(rotation);
                        applyOverlay();
                        startSession(camera);
                    } catch (Throwable t) {
                        Log.e(TAG, role.label + " stream setup failed", t);
                        closeDevice();
                        reopenNotBefore = SystemClock.uptimeMillis() + REOPEN_BACKOFF_MS;
                        publish("Stream setup failed: " + t.getMessage());
                        return;
                    }
                    reconcile();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    onLost(camera, targetId, "CAM " + targetId + " disconnected");
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    onLost(camera, targetId, "CAM " + targetId + " error: " + errorName(error));
                }
            });
        } catch (SecurityException se) {
            opening = false;
            Log.e(TAG, role.label + " SecurityException opening CAM " + targetId, se);
            publish("No CAMERA permission");
        } catch (CameraAccessException e) {
            // Routine while another app (e.g. stock reverse) holds the camera.
            opening = false;
            Log.w(TAG, role.label + " could not open CAM " + targetId + ": " + e.getMessage());
            publish("CAM " + targetId + (e.getReason() == CameraAccessException.CAMERA_IN_USE
                ? " in use by another app" : " unavailable: " + e.getMessage()));
        } catch (Throwable t) {
            opening = false;
            Log.e(TAG, role.label + " failed opening CAM " + targetId, t);
            publish("Open failed: " + t.getMessage());
        }
    }

    /** No reopen here: the service retries when the camera is reported available again. */
    private void onLost(CameraDevice camera, String targetId, String why) {
        if (!targetId.equals(cameraId) || (device != null && device != camera)) {
            camera.close();
            return;
        }
        Log.w(TAG, role.label + " " + why);
        opening = false;
        device = camera;
        closeDevice();
        reopenNotBefore = SystemClock.uptimeMillis() + REOPEN_BACKOFF_MS;
        publish(why);
    }

    private void startSession(CameraDevice camera) throws Exception {
        final CaptureRequest.Builder request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        request.addTarget(tee.getCameraSurface());
        camera.createCaptureSession(Collections.singletonList(tee.getCameraSurface()),
            new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (device != camera) return;
                    try {
                        s.setRepeatingRequest(request.build(), null, cam);
                        // An unpowered analog input opens fine but never delivers a frame.
                        publish("CAM " + cameraId + " open\nWaiting for video signal...");
                    } catch (Throwable t) {
                        Log.e(TAG, role.label + " setRepeatingRequest failed", t);
                        publish("Stream error: " + t.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (device != camera) return;
                    Log.e(TAG, role.label + " onConfigureFailed CAM " + cameraId);
                    publish("CAM " + cameraId + " configure failed");
                }
            }, cam);
    }

    private void startRecorder() {
        try {
            Size picture = sideways(rotation) ? new Size(size.getHeight(), size.getWidth()) : size;
            final SegmentRecorder r = new SegmentRecorder(role, picture, displayAspect(), frameRate, session, enc,
                failed -> cam.post(() -> onRecorderFailed(failed)));
            recorder = r;
            tee.setEncoder(r.getInputSurface(), () -> cam.post(() -> onRecorderFailed(r)));
        } catch (Throwable t) {
            Log.e(TAG, role.label + " encoder start failed", t);
            encoderNotBefore = SystemClock.uptimeMillis() + ENCODER_BACKOFF_MS;
            cam.postDelayed(reconcileTask, ENCODER_BACKOFF_MS);
        }
    }

    private void onRecorderFailed(SegmentRecorder r) {
        if (recorder != r) return;
        retireRecorder();
        encoderNotBefore = SystemClock.uptimeMillis() + ENCODER_BACKOFF_MS;
        reconcile();
    }

    /** The recorder is stopped only after the tee has stopped drawing into its surface. */
    private void retireRecorder() {
        if (recorder == null) return;
        final SegmentRecorder r = recorder;
        recorder = null;
        tee.clearEncoder(r::stop);
        applyRotation();
    }

    /** Also ends the current segment, so a clip is never left open across an outage. */
    private void closeDevice() {
        if (device != null) {
            try {
                device.close();
            } catch (Throwable ignored) {
            }
            device = null;
        }
        retireRecorder();
        if (tee != null) {
            tee.release();
            tee = null;
        }
        teePreviews.clear();
        frameRate = 0;
        signalLost = false;
        // "Frames flowing" must not outlive the camera; the reverse confirmation reads it.
        if (status == null) status = "CAM " + cameraId + " closed";
    }

    private void publish(String newStatus) {
        status = newStatus;
        if (listeners.isEmpty()) return;
        String detail = "NONE";
        if (cameraId != null) {
            detail = "CAM " + cameraId;
            if (device != null && size != null) detail += " · " + size.getWidth() + "x" + size.getHeight();
        }
        for (Listener l : listeners) l.onPipelineState(status, detail, recorder != null);
    }

    private static String errorName(int code) {
        switch (code) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE: return "IN_USE (doublecamera?)";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE: return "MAX_CAMERAS_IN_USE";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED: return "DISABLED";
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE: return "DEVICE_ERROR";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE: return "SERVICE_ERROR";
            default: return "CODE_" + code;
        }
    }
}
