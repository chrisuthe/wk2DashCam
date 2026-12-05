package com.chrisuthe.dashcam;

import android.content.Context;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.Collections;

public class CameraSlotView extends FrameLayout {
    private static final String TAG = "WK2Dashcam";

    public interface SlotListener {
        void onRequestAssign(CameraInfoModel.Role role);
        void onToggleExpand(CameraInfoModel.Role role);
    }

    private final CameraInfoModel.Role role;
    private final CameraManager cameraManager;
    private final Handler bgHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final TextureView textureView;
    private final TextView headerBadge;
    private final TextView statusText;

    private String cameraId;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private boolean surfaceReady = false;
    private boolean opening = false;
    private String activeSizeLabel = "";
    private int framesSinceTick = 0;
    private long lastFpsTickMs = 0;

    public CameraSlotView(Context ctx, CameraInfoModel.Role role, CameraManager cm, Handler bgHandler, SlotListener listener) {
        super(ctx);
        this.role = role;
        this.cameraManager = cm;
        this.bgHandler = bgHandler;

        setBackgroundColor(Color.parseColor("#111316"));
        setPadding(2, 2, 2, 2);

        textureView = new TextureView(ctx);
        LayoutParams tvLp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        addView(textureView, tvLp);

        statusText = new TextView(ctx);
        statusText.setTextColor(Color.parseColor("#9AA3AE"));
        statusText.setTextSize(16);
        statusText.setTypeface(Typeface.MONOSPACE);
        statusText.setGravity(Gravity.CENTER);
        statusText.setText("UNASSIGNED\nTap badge to select camera");
        addView(statusText, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        headerBadge = new TextView(ctx);
        headerBadge.setTextColor(Color.WHITE);
        headerBadge.setBackgroundColor(Color.parseColor("#CC1B2028"));
        headerBadge.setTextSize(14);
        headerBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        headerBadge.setPadding(18, 10, 18, 10);
        LayoutParams badgeLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        badgeLp.setMargins(12, 12, 12, 12);
        addView(headerBadge, badgeLp);

        headerBadge.setOnClickListener(v -> listener.onRequestAssign(role));
        textureView.setOnClickListener(v -> listener.onToggleExpand(role));

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                surfaceReady = true;
                openIfReady();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                surfaceReady = false;
                closeCamera();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                if (cameraId == null || captureSession == null) return;
                framesSinceTick++;
                long now = System.currentTimeMillis();
                if (lastFpsTickMs == 0) {
                    lastFpsTickMs = now;
                    Log.i(TAG, role.label + " FIRST FRAME rendered for CAM " + cameraId);
                } else if (now - lastFpsTickMs >= 1000) {
                    int fps = Math.round(framesSinceTick * 1000f / (now - lastFpsTickMs));
                    framesSinceTick = 0;
                    lastFpsTickMs = now;
                    updateBadge("CAM " + cameraId + " · " + activeSizeLabel + " · " + fps + "fps");
                }
            }
        });

        updateBadge("NONE");
    }

    public CameraInfoModel.Role getRole() {
        return role;
    }

    public String getCameraId() {
        return cameraId;
    }

    public void setCameraId(String newCamId) {
        if ((cameraId == null && newCamId == null) || (cameraId != null && cameraId.equals(newCamId))) {
            if (cameraDevice == null && surfaceReady && cameraId != null) {
                openIfReady();
            }
            return;
        }
        closeCamera();
        this.cameraId = newCamId;
        if (cameraId == null) {
            updateBadge("NONE");
            setStatus("UNASSIGNED\nTap " + role.label + " badge to assign");
        } else {
            updateBadge("CAM " + cameraId);
            setStatus("Opening CAM " + cameraId + "...");
            openIfReady();
        }
    }

    public void openIfReady() {
        Log.i(TAG, role.label + " openIfReady: surfaceReady=" + surfaceReady + " camId=" + cameraId + " dev=" + (cameraDevice != null) + " opening=" + opening);
        if (!surfaceReady || cameraId == null || cameraDevice != null || opening) return;
        opening = true;
        final String targetId = cameraId;
        bgHandler.post(() -> {
            try {
                Log.i(TAG, role.label + " querying characteristics for CAM " + targetId);
                CameraCharacteristics cc = cameraManager.getCameraCharacteristics(targetId);
                Integer lf = cc.get(CameraCharacteristics.LENS_FACING);
                boolean isExt = (lf != null && lf == CameraCharacteristics.LENS_FACING_EXTERNAL);
                StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                Size sz = CameraInfoModel.pickBestPreviewSize(map, isExt);
                SurfaceTexture st = textureView.getSurfaceTexture();
                if (st == null) {
                    Log.w(TAG, role.label + " SurfaceTexture null!");
                    opening = false;
                    return;
                }
                st.setDefaultBufferSize(sz.getWidth(), sz.getHeight());
                activeSizeLabel = sz.getWidth() + "x" + sz.getHeight();
                framesSinceTick = 0;
                lastFpsTickMs = 0;
                mainHandler.post(() -> updateBadge("CAM " + targetId + " · " + activeSizeLabel));

                Log.i(TAG, role.label + " calling openCamera(" + targetId + ") size=" + sz.getWidth() + "x" + sz.getHeight());
                cameraManager.openCamera(targetId, bgHandler::post, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        Log.i(TAG, role.label + " onOpened CAM " + targetId);
                        opening = false;
                        cameraDevice = camera;
                        startPreview(camera, st);
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        Log.w(TAG, role.label + " onDisconnected CAM " + targetId);
                        opening = false;
                        camera.close();
                        if (cameraDevice == camera) cameraDevice = null;
                        setStatus("CAM " + targetId + " disconnected");
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        opening = false;
                        camera.close();
                        if (cameraDevice == camera) cameraDevice = null;
                        String reason = errorName(error);
                        Log.e(TAG, role.label + " CAM " + targetId + " error: " + reason);
                        setStatus("CAM " + targetId + " error: " + reason);
                    }
                });
                Log.i(TAG, role.label + " openCamera(" + targetId + ") returned");
            } catch (SecurityException se) {
                opening = false;
                Log.e(TAG, role.label + " SecurityException opening CAM " + targetId, se);
                setStatus("No CAMERA permission");
            } catch (Throwable t) {
                opening = false;
                Log.e(TAG, "Failed opening CAM " + targetId, t);
                setStatus("Open failed: " + t.getMessage());
            }
        });
    }

    private void startPreview(CameraDevice camera, SurfaceTexture st) {
        try {
            Surface surface = new Surface(st);
            CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(surface);
            camera.createCaptureSession(Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    Log.i(TAG, role.label + " onConfigured CAM " + cameraId);
                    if (cameraDevice == null) return;
                    captureSession = session;
                    try {
                        session.setRepeatingRequest(req.build(), null, bgHandler);
                        setStatus(null);
                    } catch (Throwable t) {
                        Log.e(TAG, role.label + " setRepeatingRequest failed", t);
                        setStatus("Preview error: " + t.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    Log.e(TAG, role.label + " onConfigureFailed CAM " + cameraId);
                    setStatus("CAM " + cameraId + " configure failed");
                }
            }, bgHandler);
        } catch (Throwable t) {
            setStatus("Session error: " + t.getMessage());
        }
    }

    public void closeCamera() {
        opening = false;
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
        } catch (Throwable ignored) {}
    }

    private void updateBadge(String detail) {
        mainHandler.post(() -> headerBadge.setText(role.label + "  [" + detail + "]  ▾"));
    }

    private void setStatus(String msg) {
        mainHandler.post(() -> {
            if (msg == null) {
                statusText.setVisibility(GONE);
            } else {
                statusText.setText(msg);
                statusText.setVisibility(VISIBLE);
            }
        });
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
