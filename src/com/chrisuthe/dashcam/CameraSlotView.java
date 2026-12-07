package com.chrisuthe.dashcam;

import android.content.Context;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Live view for one role. The camera itself belongs to the service's CameraPipeline. */
public class CameraSlotView extends FrameLayout implements CameraPipeline.Listener {
    public interface SlotListener {
        void onRequestAssign(CameraInfoModel.Role role);
        void onToggleExpand(CameraInfoModel.Role role);
    }

    private final CameraInfoModel.Role role;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final TextureView textureView;
    private final TextView headerBadge;
    private final TextView statusText;

    private CameraPipeline pipeline;
    private SurfaceTexture surface;
    private SurfaceTexture attached;
    // Handed back by unbindPipeline() but possibly still being drawn into.
    private SurfaceTexture detaching;
    private boolean releaseAfterDetach;
    private boolean stamped = true;

    private String detail = "NONE";
    private boolean recording;
    private boolean streaming;
    private int fps;
    private int framesSinceTick = 0;
    private long lastFpsTickMs = 0;

    public CameraSlotView(Context ctx, CameraInfoModel.Role role, SlotListener listener) {
        super(ctx);
        this.role = role;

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
                surface = st;
                syncAttach();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                surface = null;
                // Returning false keeps st alive until the pipeline has stopped drawing into it.
                if (attached == st && pipeline != null) {
                    attached = null;
                    pipeline.detachPreview(st, st::release);
                    return false;
                }
                if (detaching == st) {
                    releaseAfterDetach = true;
                    return false;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                if (!streaming) return;
                framesSinceTick++;
                long now = System.currentTimeMillis();
                if (lastFpsTickMs == 0) {
                    lastFpsTickMs = now;
                } else if (now - lastFpsTickMs >= 1000) {
                    fps = Math.round(framesSinceTick * 1000f / (now - lastFpsTickMs));
                    framesSinceTick = 0;
                    lastFpsTickMs = now;
                    renderBadge();
                }
            }
        });

        renderBadge();
    }

    public CameraInfoModel.Role getRole() {
        return role;
    }

    void bindPipeline(CameraPipeline p) {
        pipeline = p;
        p.addListener(this);
        syncAttach();
    }

    void unbindPipeline() {
        if (pipeline == null) return;
        if (attached != null) {
            final SurfaceTexture st = attached;
            attached = null;
            detaching = st;
            releaseAfterDetach = false;
            pipeline.detachPreview(st, () -> mainHandler.post(() -> {
                if (detaching != st) return;
                detaching = null;
                if (releaseAfterDetach) st.release();
            }));
        }
        pipeline.removeListener(this);
        pipeline = null;
        streaming = false;
    }

    private void syncAttach() {
        if (pipeline == null || surface == null || attached == surface) return;
        attached = surface;
        if (detaching == surface) detaching = null;
        pipeline.attachPreview(surface, stamped);
    }

    @Override
    public void onPipelineState(String status, String newDetail, boolean nowRecording) {
        mainHandler.post(() -> {
            detail = newDetail;
            recording = nowRecording;
            streaming = status == null;
            if (!streaming) {
                fps = 0;
                framesSinceTick = 0;
                lastFpsTickMs = 0;
            }
            if (status == null) {
                statusText.setVisibility(GONE);
            } else {
                statusText.setText(status);
                statusText.setVisibility(VISIBLE);
            }
            renderBadge();
        });
    }

    /** For the reverse overlay, where the picture should be clean. */
    /** Shows the bare picture, without the video overlay. Call before the view is attached. */
    void hideVideoOverlay() {
        stamped = false;
    }

    void hideBadge() {
        headerBadge.setVisibility(GONE);
    }

    private void renderBadge() {
        String text = role.label + "  [" + detail + (fps > 0 ? " · " + fps + "fps" : "") + "]";
        if (recording) text += "  ● REC";
        headerBadge.setText(text + "  ▾");
        headerBadge.setTextColor(recording ? Color.parseColor("#FF6B6B") : Color.WHITE);
    }
}
