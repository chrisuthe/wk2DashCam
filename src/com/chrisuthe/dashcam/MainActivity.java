package com.chrisuthe.dashcam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.camera2.CameraManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity implements CameraSlotView.SlotListener {
    private static final String TAG = "WK2Dashcam";
    private static final int REQ_CAMERA = 1001;

    private CameraManager cameraManager;
    private HandlerThread camThread;
    private Handler bgHandler;

    private TextView infoBanner;
    private LinearLayout gridContainer;
    private final Map<CameraInfoModel.Role, CameraSlotView> slots = new EnumMap<>(CameraInfoModel.Role.class);
    private List<CameraInfoModel.CamEntry> availableCams = new ArrayList<>();
    private CameraInfoModel.Role expandedRole = null;
    private boolean quadMode = false; // false = 2-up (Front+Rear), true = 4-up (Front+Rear+Left+Right)

    private final Runnable debouncedRefresh = () -> refreshInventory(false);

    private final CameraManager.AvailabilityCallback availCb = new CameraManager.AvailabilityCallback() {
        @Override
        public void onCameraAvailable(String cameraId) {
            gridContainer.removeCallbacks(debouncedRefresh);
            gridContainer.postDelayed(debouncedRefresh, 300);
        }

        @Override
        public void onCameraUnavailable(String cameraId) {
            gridContainer.removeCallbacks(debouncedRefresh);
            gridContainer.postDelayed(debouncedRefresh, 300);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        camThread = new HandlerThread("WK2DashcamCam");
        camThread.start();
        bgHandler = new Handler(camThread.getLooper());

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0A0C0F"));

        // Top control bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setBackgroundColor(Color.parseColor("#161A20"));
        topBar.setPadding(20, 14, 20, 14);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        infoBanner = new TextView(this);
        infoBanner.setTextColor(Color.parseColor("#E6EDF3"));
        infoBanner.setTextSize(15);
        infoBanner.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        infoBanner.setText("WK2 DASHCAM · Scanning cameras...");
        topBar.addView(infoBanner, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnList = makeBarButton("CAMERAS");
        btnList.setOnClickListener(v -> showCameraListDialog());
        topBar.addView(btnList);

        Button btnMode = makeBarButton("2-UP / QUAD");
        btnMode.setOnClickListener(v -> {
            expandedRole = null;
            quadMode = !quadMode;
            rebuildGrid();
        });
        topBar.addView(btnMode);

        root.addView(topBar, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        gridContainer = new LinearLayout(this);
        gridContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(gridContainer, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
            slots.put(role, new CameraSlotView(this, role, cameraManager, bgHandler, this));
        }

        setContentView(root);
        rebuildGrid();

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    private Button makeBarButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor("#252C37"));
        b.setTextSize(13);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(12, 0, 0, 0);
        b.setLayoutParams(lp);
        b.setPadding(20, 10, 20, 10);
        return b;
    }

    @Override
    protected void onResume() {
        super.onResume();
        cameraManager.registerAvailabilityCallback(availCb, bgHandler);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            refreshInventory(true);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        cameraManager.unregisterAvailabilityCallback(availCb);
        for (CameraSlotView slot : slots.values()) {
            slot.closeCamera();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (camThread != null) {
            camThread.quitSafely();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_CAMERA && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            refreshInventory(true);
        }
    }

    private void refreshInventory(boolean openSlots) {
        availableCams = CameraInfoModel.enumerate(cameraManager);
        int extCount = 0;
        for (CameraInfoModel.CamEntry c : availableCams) {
            if (c.isExternal) extCount++;
        }
        infoBanner.setText("WK2 DASHCAM · " + availableCams.size() + " CAMS (" + extCount + " USB)");
        Log.i(TAG, "Enumerated " + availableCams.size() + " cameras (" + extCount + " external/USB)");
        if (openSlots) {
            for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
                String assigned = CameraInfoModel.getAssignedCamera(this, role, availableCams);
                CameraSlotView v = slots.get(role);
                if (v != null && isSlotVisible(role)) {
                    v.setCameraId(assigned);
                }
            }
        }
    }

    private boolean isSlotVisible(CameraInfoModel.Role role) {
        if (expandedRole != null) return role == expandedRole;
        if (quadMode) return true;
        return role == CameraInfoModel.Role.FRONT || role == CameraInfoModel.Role.REAR;
    }

    private void rebuildGrid() {
        gridContainer.removeAllViews();
        for (CameraSlotView v : slots.values()) {
            if (v.getParent() != null) {
                ((LinearLayout) v.getParent()).removeView(v);
            }
        }

        if (expandedRole != null) {
            for (CameraInfoModel.Role r : CameraInfoModel.Role.values()) {
                if (r != expandedRole) slots.get(r).closeCamera();
            }
            CameraSlotView v = slots.get(expandedRole);
            gridContainer.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
            v.setCameraId(CameraInfoModel.getAssignedCamera(this, expandedRole, availableCams));
            return;
        }

        if (!quadMode) {
            // 2-up vertical stack (Front on top, Rear on bottom — great for portrait 1080x1920!)
            slots.get(CameraInfoModel.Role.LEFT).closeCamera();
            slots.get(CameraInfoModel.Role.RIGHT).closeCamera();
            for (CameraInfoModel.Role r : new CameraInfoModel.Role[]{CameraInfoModel.Role.FRONT, CameraInfoModel.Role.REAR}) {
                CameraSlotView v = slots.get(r);
                gridContainer.addView(v, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
                v.setCameraId(CameraInfoModel.getAssignedCamera(this, r, availableCams));
            }
        } else {
            // 2x2 quad view
            LinearLayout row1 = new LinearLayout(this);
            row1.setOrientation(LinearLayout.HORIZONTAL);
            row1.addView(slots.get(CameraInfoModel.Role.FRONT), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            row1.addView(slots.get(CameraInfoModel.Role.REAR), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

            LinearLayout row2 = new LinearLayout(this);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            row2.addView(slots.get(CameraInfoModel.Role.LEFT), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            row2.addView(slots.get(CameraInfoModel.Role.RIGHT), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

            gridContainer.addView(row1, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            gridContainer.addView(row2, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

            for (CameraInfoModel.Role r : CameraInfoModel.Role.values()) {
                slots.get(r).setCameraId(CameraInfoModel.getAssignedCamera(this, r, availableCams));
            }
        }
    }

    @Override
    public void onRequestAssign(CameraInfoModel.Role role) {
        availableCams = CameraInfoModel.enumerate(cameraManager);
        String[] labels = new String[availableCams.size() + 1];
        labels[0] = "None (unassign)";
        for (int i = 0; i < availableCams.size(); i++) {
            labels[i + 1] = availableCams.get(i).summary();
        }
        new AlertDialog.Builder(this)
            .setTitle("Assign " + role.label + " Camera")
            .setItems(labels, (d, which) -> {
                String picked = (which == 0) ? null : availableCams.get(which - 1).id;
                CameraInfoModel.setAssignedCamera(this, role, picked);
                slots.get(role).setCameraId(picked);
            })
            .show();
    }

    @Override
    public void onToggleExpand(CameraInfoModel.Role role) {
        expandedRole = (expandedRole == role) ? null : role;
        rebuildGrid();
    }

    private void showCameraListDialog() {
        availableCams = CameraInfoModel.enumerate(cameraManager);
        StringBuilder sb = new StringBuilder();
        for (CameraInfoModel.CamEntry c : availableCams) {
            sb.append("• ").append(c.summary()).append("\n");
        }
        new AlertDialog.Builder(this)
            .setTitle("Detected Camera2 Devices (" + availableCams.size() + ")")
            .setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .show();
    }
}
