package com.chrisuthe.dashcam;

import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import java.util.Collections;

/**
 * One role's camera, owned by the service. The camera stays open while a preview is
 * attached or recording is on. It streams into a FrameTee, so previews and the recorder
 * come and go without touching the capture session. All state lives on the camera thread.
 */
final class CameraPipeline {
    private static final String TAG = "WK2Dashcam";
    private static final long REOPEN_BACKOFF_MS = 3000;
    private static final long ENCODER_BACKOFF_MS = 5000;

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
    private SurfaceTexture previewTex;
    private boolean recordWanted;
    private DvrSettings settings;
    private ClipStore store;

    private CameraDevice device;
    private boolean opening;
    private Size size;
    private FrameTee tee;
    private SurfaceTexture teePreview;
    private SegmentRecorder recorder;
    private long reopenNotBefore;
    private long encoderNotBefore;

    private Listener listener;
    private String status;

    CameraPipeline(CameraInfoModel.Role role, CameraManager cameraManager, Handler cam, Handler enc) {
        this.role = role;
        this.cameraManager = cameraManager;
        this.cam = cam;
        this.enc = enc;
    }

    void setListener(Listener l) {
        cam.post(() -> {
            listener = l;
            publish(status);
        });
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

    void attachPreview(SurfaceTexture tex) {
        cam.post(() -> {
            previewTex = tex;
            reconcile();
        });
    }

    /** after runs once nothing draws into tex any more, so it is safe to release. */
    void detachPreview(SurfaceTexture tex, Runnable after) {
        cam.post(() -> {
            if (previewTex == tex) previewTex = null;
            if (tee != null && teePreview == tex) {
                teePreview = null;
                tee.clearPreview(tex, after);
            } else if (after != null) {
                after.run();
            }
            reconcile();
        });
    }

    void setRecording(boolean on, DvrSettings settings, ClipStore store) {
        cam.post(() -> {
            recordWanted = on;
            this.settings = settings;
            this.store = store;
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
        previewTex = null;
        listener = null;
        closeDevice();
    }

    private void reconcile() {
        cam.removeCallbacks(reconcileTask);
        long now = SystemClock.uptimeMillis();
        boolean canRecord = recordWanted && now >= encoderNotBefore;
        if (recordWanted && !canRecord) cam.postDelayed(reconcileTask, encoderNotBefore - now);

        if (cameraId == null || (previewTex == null && !canRecord)) {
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

        if (canRecord && recorder == null) startRecorder();
        if (!recordWanted && recorder != null) retireRecorder();
        if (previewTex == null && recorder == null) {
            closeDevice();
            return;
        }
        if (previewTex != null && teePreview != previewTex) {
            teePreview = previewTex;
            tee.setPreview(previewTex);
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
                        tee = new FrameTee(role.label, size);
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
                        publish(null);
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
            final SegmentRecorder r = new SegmentRecorder(role, size, settings, store, enc,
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
        teePreview = null;
    }

    private void publish(String newStatus) {
        status = newStatus;
        if (listener == null) return;
        String detail = "NONE";
        if (cameraId != null) {
            detail = "CAM " + cameraId;
            if (device != null && size != null) detail += " · " + size.getWidth() + "x" + size.getHeight();
        }
        listener.onPipelineState(status, detail, recorder != null);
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
