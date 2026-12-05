package com.chrisuthe.dashcam;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Full-screen camera view drawn over whatever app is in front. Main thread only. */
final class ReverseOverlay implements CameraSlotView.SlotListener {
    static final int LAYOUT_REAR = 0;
    static final int LAYOUT_REAR_SIDES = 1;
    static final int LAYOUT_QUAD = 2;
    static final String[] LAYOUT_NAMES = {"Rear full screen", "Rear + left/right", "Quad"};

    private final DashcamService service;
    private final WindowManager windowManager;
    private final List<CameraSlotView> slots = new ArrayList<>();
    private FrameLayout root;

    ReverseOverlay(DashcamService service) {
        this.service = service;
        this.windowManager = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
    }

    boolean isShown() {
        return root != null;
    }

    void show(int layout) {
        if (root != null) return;
        root = new FrameLayout(service);
        root.setBackgroundColor(Color.BLACK);
        // Keep the badge and close button clear of the status bar.
        root.setFitsSystemWindows(true);

        LinearLayout grid = new LinearLayout(service);
        grid.setOrientation(LinearLayout.VERTICAL);
        if (layout == LAYOUT_QUAD) {
            grid.addView(row(CameraInfoModel.Role.FRONT, CameraInfoModel.Role.REAR), weighted(1f));
            grid.addView(row(CameraInfoModel.Role.LEFT, CameraInfoModel.Role.RIGHT), weighted(1f));
        } else if (layout == LAYOUT_REAR_SIDES) {
            grid.addView(slot(CameraInfoModel.Role.REAR), weighted(2f));
            grid.addView(row(CameraInfoModel.Role.LEFT, CameraInfoModel.Role.RIGHT), weighted(1f));
        } else {
            grid.addView(slot(CameraInfoModel.Role.REAR), weighted(1f));
        }
        root.addView(grid, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView close = new TextView(service);
        close.setText("✕");
        close.setTextColor(Color.WHITE);
        close.setTextSize(26);
        close.setTypeface(Typeface.DEFAULT_BOLD);
        close.setGravity(Gravity.CENTER);
        close.setBackgroundColor(Color.parseColor("#99000000"));
        close.setOnClickListener(v -> service.hideOverlay());
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(120, 120, Gravity.TOP | Gravity.END);
        closeLp.setMargins(16, 16, 16, 16);
        root.addView(close, closeLp);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // TextureView only renders in a hardware-accelerated window.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE);
        windowManager.addView(root, lp);
        for (CameraSlotView s : slots) s.bindPipeline(service.pipeline(s.getRole()));
    }

    void hide() {
        if (root == null) return;
        for (CameraSlotView s : slots) s.unbindPipeline();
        slots.clear();
        windowManager.removeView(root);
        root = null;
    }

    private CameraSlotView slot(CameraInfoModel.Role role) {
        CameraSlotView v = new CameraSlotView(service, role, this);
        slots.add(v);
        return v;
    }

    private LinearLayout row(CameraInfoModel.Role left, CameraInfoModel.Role right) {
        LinearLayout row = new LinearLayout(service);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(slot(left), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        row.addView(slot(right), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        return row;
    }

    private static LinearLayout.LayoutParams weighted(float weight) {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, weight);
    }

    // Cameras are assigned in the main activity, not from the overlay.
    @Override
    public void onRequestAssign(CameraInfoModel.Role role) {
    }

    @Override
    public void onToggleExpand(CameraInfoModel.Role role) {
    }
}
