package com.chrisuthe.dashcam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.camera2.CameraManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity implements CameraSlotView.SlotListener {
    private static final String TAG = "WK2Dashcam";
    private static final int REQ_CAMERA = 1001;
    private static final int TEST_OVERLAY = 8;

    private CameraManager cameraManager;
    private DashcamService service;
    private boolean bindRequested;

    private TextView infoBanner;
    private TextView dvrStatus;
    private Button btnRec;
    private LinearLayout gridContainer;
    private final Map<CameraInfoModel.Role, CameraSlotView> slots = new EnumMap<>(CameraInfoModel.Role.class);
    private List<CameraInfoModel.CamEntry> availableCams = new ArrayList<>();
    private CameraInfoModel.Role expandedRole = null;
    private CameraInfoModel.Role expandedBeforeReverse;
    private boolean reverseView;
    private boolean quadMode = false; // false = 2-up (Front+Rear), true = 4-up (Front+Rear+Left+Right)

    private final Runnable debouncedRefresh = this::refreshInventory;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((DashcamService.LocalBinder) binder).getService();
            for (CameraSlotView slot : slots.values()) {
                slot.bindPipeline(service.pipeline(slot.getRole()));
            }
            service.setStateListener(MainActivity.this::renderDvrState);
            service.setReverseListener(MainActivity.this::onReverse);
            service.refreshAssignments();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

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

        LinearLayout dvrBar = new LinearLayout(this);
        dvrBar.setOrientation(LinearLayout.HORIZONTAL);
        dvrBar.setBackgroundColor(Color.parseColor("#11151A"));
        dvrBar.setPadding(20, 10, 20, 10);
        dvrBar.setGravity(Gravity.CENTER_VERTICAL);

        dvrStatus = new TextView(this);
        dvrStatus.setTextColor(Color.parseColor("#9AA3AE"));
        dvrStatus.setTextSize(13);
        dvrStatus.setTypeface(Typeface.MONOSPACE);
        dvrBar.addView(dvrStatus, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnRec = makeBarButton("● REC");
        btnRec.setOnClickListener(v -> toggleRecording());
        dvrBar.addView(btnRec);

        Button btnLock = makeBarButton("LOCK CLIP");
        btnLock.setOnClickListener(v -> lockClip());
        dvrBar.addView(btnLock);

        Button btnDvr = makeBarButton("DVR SETUP");
        btnDvr.setOnClickListener(v -> showDvrSettings());
        dvrBar.addView(btnDvr);

        root.addView(dvrBar, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        renderDvrState(false);

        gridContainer = new LinearLayout(this);
        gridContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(gridContainer, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
            slots.put(role, new CameraSlotView(this, role, this));
        }

        setContentView(root);
        rebuildGrid();

        List<String> wanted = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.CAMERA);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!wanted.isEmpty()) {
            requestPermissions(wanted.toArray(new String[0]), REQ_CAMERA);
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
    protected void onStart() {
        super.onStart();
        cameraManager.registerAvailabilityCallback(availCb, null);
        // Started as well as bound, so the service outlives this activity while recording.
        Intent intent = new Intent(this, DashcamService.class);
        startService(intent);
        bindRequested = bindService(intent, connection, Context.BIND_AUTO_CREATE);
        refreshInventory();
    }

    @Override
    protected void onStop() {
        super.onStop();
        cameraManager.unregisterAvailabilityCallback(availCb);
        gridContainer.removeCallbacks(debouncedRefresh);
        for (CameraSlotView slot : slots.values()) {
            slot.unbindPipeline();
        }
        onReverse(false);
        if (service != null) {
            service.setStateListener(null);
            service.setReverseListener(null);
            service = null;
        }
        if (bindRequested) {
            unbindService(connection);
            bindRequested = false;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_CAMERA
                && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            refreshInventory();
        }
    }

    private void refreshInventory() {
        availableCams = CameraInfoModel.enumerate(cameraManager);
        int extCount = 0;
        for (CameraInfoModel.CamEntry c : availableCams) {
            if (c.isExternal) extCount++;
        }
        infoBanner.setText("WK2 DASHCAM · " + availableCams.size() + " CAMS (" + extCount + " USB)");
        Log.i(TAG, "Enumerated " + availableCams.size() + " cameras (" + extCount + " external/USB)");
        if (service != null) service.refreshAssignments();
    }

    /** In reverse the rear camera takes the whole screen, then the previous layout comes back. */
    private void onReverse(boolean on) {
        if (on == reverseView) return;
        reverseView = on;
        if (on) {
            expandedBeforeReverse = expandedRole;
            expandedRole = CameraInfoModel.Role.REAR;
        } else {
            expandedRole = expandedBeforeReverse;
        }
        rebuildGrid();
    }

    // Slots open and close their camera by entering and leaving the layout.
    private void rebuildGrid() {
        gridContainer.removeAllViews();
        for (CameraSlotView v : slots.values()) {
            if (v.getParent() != null) {
                ((LinearLayout) v.getParent()).removeView(v);
            }
        }

        if (expandedRole != null) {
            gridContainer.addView(slots.get(expandedRole), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
            return;
        }

        if (!quadMode) {
            // 2-up vertical stack: Front on top, Rear below, for the portrait 1080x1920 panel.
            for (CameraInfoModel.Role r : new CameraInfoModel.Role[]{CameraInfoModel.Role.FRONT, CameraInfoModel.Role.REAR}) {
                gridContainer.addView(slots.get(r), new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            }
        } else {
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
        }
    }

    private void toggleRecording() {
        if (service == null) return;
        if (service.isRecording()) {
            service.stopRecording();
        } else if (!service.startRecording()) {
            Toast.makeText(this, "Can't record: CAMERA permission missing", Toast.LENGTH_LONG).show();
        }
    }

    private void lockClip() {
        if (service == null || !service.isRecording()) {
            Toast.makeText(this, "Not recording", Toast.LENGTH_SHORT).show();
            return;
        }
        service.lockClip();
        Toast.makeText(this, "Locked current + previous clip", Toast.LENGTH_SHORT).show();
    }

    private void renderDvrState(boolean recording) {
        DvrSettings s = DvrSettings.load(this);
        btnRec.setText(recording ? "■ STOP" : "● REC");
        btnRec.setBackgroundColor(Color.parseColor(recording ? "#B3261E" : "#252C37"));
        dvrStatus.setTextColor(Color.parseColor(recording ? "#FF6B6B" : "#9AA3AE"));
        dvrStatus.setText((recording ? "● RECORDING · " : "DVR idle · ")
            + s.segmentMinutes + " min " + (s.hevc ? "H.265" : "H.264") + " · " + s.quotaGb + " GB loop");
    }

    /** Sends the user to the system screen that grants draw-over-apps. */
    private boolean ensureOverlayPermission() {
        if (Settings.canDrawOverlays(this)) return true;
        Toast.makeText(this, "Allow display over other apps for the overlay", Toast.LENGTH_LONG).show();
        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:" + getPackageName())));
        return false;
    }

    private void testOverlay() {
        if (service == null || !ensureOverlayPermission()) return;
        service.showOverlay(DvrSettings.load(this).reverseLayout);
    }

    private void showDvrSettings() {
        DvrSettings s = DvrSettings.load(this);
        String[] items = new String[9];
        items[DvrSettings.SEGMENT] = "Segment length: " + s.segmentMinutes + " min";
        items[DvrSettings.CODEC] = "Codec: " + (s.hevc ? "H.265 (HEVC)" : "H.264");
        items[DvrSettings.STORAGE] = "Storage: " + s.storageLabel(this);
        items[DvrSettings.QUOTA] = "Loop quota: " + s.quotaGb + " GB";
        items[DvrSettings.AUTOSTART] = "Record on boot: " + (s.autostart ? "ON" : "OFF");
        items[DvrSettings.REVERSE] = "Reverse overlay: " + (s.reverseOverlay ? "ON" : "OFF");
        items[DvrSettings.REVERSE_LAYOUT] = "Reverse layout: " + ReverseOverlay.LAYOUT_NAMES[s.reverseLayout];
        items[DvrSettings.REVERSE_HOLD] = "Hold after reverse: " + s.reverseHoldSeconds + " s";
        items[TEST_OVERLAY] = "Show overlay now (test)";
        new AlertDialog.Builder(this)
            .setTitle("Setup (DVR changes apply on next REC)")
            .setItems(items, (d, which) -> {
                if (which == TEST_OVERLAY) {
                    testOverlay();
                    return;
                }
                DvrSettings.cycle(this, which);
                if (which == DvrSettings.REVERSE) ensureOverlayPermission();
                showDvrSettings();
            })
            .setPositiveButton("Done", (d, w) ->
                renderDvrState(service != null && service.isRecording()))
            .show();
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
                if (service != null) service.refreshAssignments();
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
