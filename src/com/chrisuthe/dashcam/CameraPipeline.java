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
import android.view.Surface;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One role's camera, owned by the service. The camera stays open while a preview is
 * attached or recording is on, and its session is rebuilt whenever that set changes.
 * All state lives on the camera thread.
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
    private Surface previewSurface;
    private boolean recordWanted;
    private DvrSettings settings;
    private ClipStore store;

    private CameraDevice device;
    private boolean opening;
    private Size size;
    private CameraCaptureSession session;
    private int sessionGen;
    private boolean configuring;
    private List<Surface> activeOutputs = Collections.emptyList();
    private SegmentRecorder recorder;
    // Set when the HAL refuses preview + record streams together; recording wins.
    private boolean previewRejected;
    private long reopenNotBefore;
    private long encoderNotBefore;
    // Surfaces and recorders still referenced by the live session; freed once it is replaced.
    private final List<Runnable> retired = new ArrayList<>();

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
                previewRejected = false;
                reopenNotBefore = 0;
            }
            reconcile();
        });
    }

    void attachPreview(SurfaceTexture tex) {
        cam.post(() -> {
            if (previewTex != tex) {
                retirePreviewSurface();
                previewTex = tex;
            }
            reconcile();
        });
    }

    /** after runs once the camera has stopped drawing into tex, so it is safe to release. */
    void detachPreview(SurfaceTexture tex, Runnable after) {
        cam.post(() -> {
            if (previewTex == tex) {
                retirePreviewSurface();
                previewTex = null;
            }
            if (after != null) retired.add(after);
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
        retirePreviewSurface();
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
            flushRetired();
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

        List<Surface> desired = new ArrayList<>();
        if (previewTex != null && !(previewRejected && recorder != null)) {
            if (previewSurface == null) {
                previewTex.setDefaultBufferSize(size.getWidth(), size.getHeight());
                previewSurface = new Surface(previewTex);
            }
            desired.add(previewSurface);
        }
        if (recorder != null) desired.add(recorder.getInputSurface());

        if (desired.isEmpty()) {
            closeDevice();
            return;
        }
        if (desired.equals(activeOutputs)) {
            if (!configuring) flushRetired();
            return;
        }
        configure(desired);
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
                    } else {
                        Log.i(TAG, role.label + " onOpened CAM " + targetId);
                        device = camera;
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

    private void configure(List<Surface> desired) {
        final int gen = ++sessionGen;
        final boolean both = desired.size() > 1;
        configuring = true;
        activeOutputs = desired;
        session = null;
        try {
            device.createCaptureSession(desired, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (gen != sessionGen || device == null) return;
                    configuring = false;
                    session = s;
                    flushRetired();
                    try {
                        s.setRepeatingRequest(buildRequest(desired), null, cam);
                        boolean previewLive = previewSurface != null && desired.contains(previewSurface);
                        publish(previewTex != null && !previewLive
                            ? "RECORDING\nNo live view: camera can't run two streams" : null);
                    } catch (Throwable t) {
                        Log.e(TAG, role.label + " setRepeatingRequest failed", t);
                        publish("Stream error: " + t.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (gen != sessionGen) return;
                    Log.e(TAG, role.label + " onConfigureFailed CAM " + cameraId + " outputs=" + desired.size());
                    configuring = false;
                    activeOutputs = Collections.emptyList();
                    flushRetired();
                    if (both && !previewRejected) {
                        previewRejected = true;
                        reconcile();
                    } else {
                        publish("CAM " + cameraId + " configure failed");
                    }
                }
            }, cam);
        } catch (Throwable t) {
            Log.e(TAG, role.label + " createCaptureSession failed", t);
            configuring = false;
            activeOutputs = Collections.emptyList();
            publish("Session error: " + t.getMessage());
        }
    }

    private CaptureRequest buildRequest(List<Surface> targets) throws Exception {
        CaptureRequest.Builder b;
        try {
            b = device.createCaptureRequest(recorder != null
                ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        } catch (IllegalArgumentException e) {
            b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        }
        for (Surface s : targets) b.addTarget(s);
        return b.build();
    }

    private void startRecorder() {
        try {
            recorder = new SegmentRecorder(role, size, settings, store, enc,
                r -> cam.post(() -> onRecorderFailed(r)));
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

    private void retireRecorder() {
        if (recorder == null) return;
        final SegmentRecorder r = recorder;
        recorder = null;
        retired.add(r::stop);
    }

    private void retirePreviewSurface() {
        if (previewSurface == null) return;
        final Surface s = previewSurface;
        previewSurface = null;
        retired.add(s::release);
    }

    /** Also ends the current segment, so a clip is never left open across an outage. */
    private void closeDevice() {
        sessionGen++;
        configuring = false;
        session = null;
        activeOutputs = Collections.emptyList();
        if (device != null) {
            try {
                device.close();
            } catch (Throwable ignored) {
            }
            device = null;
        }
        retireRecorder();
        flushRetired();
    }

    private void flushRetired() {
        if (retired.isEmpty()) return;
        List<Runnable> batch = new ArrayList<>(retired);
        retired.clear();
        for (Runnable r : batch) {
            try {
                r.run();
            } catch (Throwable t) {
                Log.w(TAG, role.label + " cleanup failed", t);
            }
        }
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
