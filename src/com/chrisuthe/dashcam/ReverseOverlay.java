package com.chrisuthe.dashcam;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.hardware.camera2.CameraManager;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Floating camera view in the top two thirds of the screen, over whatever app is in front. Main thread only. */
final class ReverseOverlay implements CameraSlotView.SlotListener {
    static final int LAYOUT_REAR = 0;
    static final int LAYOUT_REAR_SIDES = 1;
    static final int LAYOUT_QUAD = 2;
    static final String[] LAYOUT_NAMES = {"Rear only", "Rear + left/right", "Quad"};
    private static final int MARGIN_PX = 16;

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

    /** onDrawn runs once, when the window is about to draw its first frame. */
    void show(int layout, Runnable onDrawn) {
        if (root != null) return;
        root = new FrameLayout(service);
        root.setBackgroundColor(Color.BLACK);
        final FrameLayout shown = root;
        shown.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                shown.getViewTreeObserver().removeOnPreDrawListener(this);
                onDrawn.run();
                return true;
            }
        });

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
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(96, 96, Gravity.TOP | Gravity.END);
        closeLp.setMargins(12, 12, 12, 12);
        root.addView(close, closeLp);

        // As large as fits the top two thirds of the screen at the picture's own shape.
        DisplayMetrics dm = service.getResources().getDisplayMetrics();
        int statusBar = statusBarHeight();
        int regionHeight = dm.heightPixels * 2 / 3 - statusBar;
        float aspect = gridAspect(layout);
        int width = Math.min(dm.widthPixels - 2 * MARGIN_PX, Math.round(regionHeight * aspect));
        int height = Math.round(width / aspect);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            width, height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Not focusable, so touches outside the picture still reach the app underneath.
            // TextureView only renders in a hardware-accelerated window.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = statusBar + (regionHeight - height) / 2;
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

    /** Width over height of the whole grid, from the rear camera's picture shape. */
    private float gridAspect(int layout) {
        float camera = 4f / 3f;
        CameraManager cm = (CameraManager) service.getSystemService(Context.CAMERA_SERVICE);
        List<CameraInfoModel.CamEntry> cams = CameraInfoModel.enumerate(cm);
        String rearId = CameraInfoModel.getAssignedCamera(service, CameraInfoModel.Role.REAR, cams);
        for (CameraInfoModel.CamEntry c : cams) {
            if (c.id.equals(rearId)) camera = c.displayAspect();
        }
        if (DvrSettings.load(service).rotation(CameraInfoModel.Role.REAR) % 180 != 0) camera = 1f / camera;
        // Rear + sides stacks a full-width picture over two half-width ones.
        return layout == LAYOUT_REAR_SIDES ? camera * 2f / 3f : camera;
    }

    private int statusBarHeight() {
        int id = service.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id != 0 ? service.getResources().getDimensionPixelSize(id) : 0;
    }

    private CameraSlotView slot(CameraInfoModel.Role role) {
        CameraSlotView v = new CameraSlotView(service, role, this);
        v.hideBadge();
        // Backing up wants the whole picture, guidelines included.
        v.hideVideoOverlay();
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
