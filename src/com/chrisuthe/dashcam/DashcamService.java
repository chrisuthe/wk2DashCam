package com.chrisuthe.dashcam;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.graphics.Bitmap;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.camera2.CameraManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Owns every camera so recording carries on with the UI in the background or the screen off. */
public class DashcamService extends Service {
    private static final String TAG = "WK2Dashcam";
    static final String ACTION_START = "com.chrisuthe.dashcam.START_RECORDING";
    static final String ACTION_STOP = "com.chrisuthe.dashcam.STOP_RECORDING";
    static final String ACTION_LOCK = "com.chrisuthe.dashcam.LOCK_CLIP";
    static final String ACTION_REVERSE_ON = "com.chrisuthe.dashcam.REVERSE_ON";
    static final String ACTION_REVERSE_OFF = "com.chrisuthe.dashcam.REVERSE_OFF";
    static final String ACTION_SHOW_OVERLAY = "com.chrisuthe.dashcam.SHOW_OVERLAY";
    private static final String CHANNEL = "dvr";
    private static final int NOTIFICATION_ID = 1;
    private static final String PREF_RECORDING = "dvr_recording_wanted";
    // Tells SyuBridge our reverse view has a picture; without it SyuBridge restores the stock view.
    private static final String ACTION_REVERSE_SHOWN = "com.chrisuthe.syubridge.REVERSE_SHOWN";

    interface StateListener {
        void onDvrState(boolean recording);
    }

    interface ReverseListener {
        void onReverse(boolean on);
    }

    class LocalBinder extends Binder {
        DashcamService getService() {
            return DashcamService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<CameraInfoModel.Role, CameraPipeline> pipelines = new EnumMap<>(CameraInfoModel.Role.class);
    private final Runnable refreshTask = this::refreshAssignments;
    private final Runnable hideOverlayTask = this::hideOverlay;
    // A service started from the background gets no camera access. Android re-checks on each
    // startForeground(), and a visible overlay window counts as foreground, so ask again
    // once the overlay is on screen and then retry the cameras.
    private final Runnable regrantTask = this::regrantCameraAccess;
    private final Runnable regrantBackupTask = () -> regrantCameraAccess();
    private final CameraPipeline.Listener rearWatch = (status, detail, rec) -> {
        if (status == null) main.post(this::confirmReverseShown);
    };

    // Held in a field: SharedPreferences keeps only a weak reference to its listeners.
    private final SharedPreferences.OnSharedPreferenceChangeListener overlayPrefsListener = (sp, key) -> {
        if (key != null && (key.startsWith("stamp_") || key.equals("dvr_drive_data"))) {
            applyOverlay(DvrSettings.load(this));
        } else if (key != null && key.startsWith(DvrSettings.ROTATION_KEY_PREFIX)) {
            applyRotation(DvrSettings.load(this));
        }
    };

    private CameraManager cameraManager;
    private GpsSource gps;
    /** GPS is running for the overlay, so the foreground service has to say it uses location. */
    private boolean usingLocation;
    private HandlerThread camThread;
    private HandlerThread encThread;
    private Handler cam;
    private boolean bound;
    private boolean recording;
    private StateListener stateListener;
    private ReverseListener reverseListener;
    // Read by the encoder thread for the gear in each frame's drive data.
    private volatile boolean reverse;
    private boolean reverseConfirmed;
    private ReverseOverlay overlay;
    private UploadWorker uploader;
    // Read by the upload thread, which must not send a clip a recorder still has open.
    private volatile ClipStore store;
    // Set instead of store while recording in the TeslaCam layout.
    private TeslaCamStore tesla;
    private Handler enc;

    private final CameraManager.AvailabilityCallback availCb = new CameraManager.AvailabilityCallback() {
        @Override
        public void onCameraAvailable(String cameraId) {
            // Covers hot-plug and a camera handed back by another app (e.g. OEM reverse).
            main.removeCallbacks(refreshTask);
            main.postDelayed(refreshTask, 1000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        camThread = new HandlerThread("WK2DashcamCam");
        camThread.start();
        cam = new Handler(camThread.getLooper());
        encThread = new HandlerThread("WK2DashcamEnc");
        encThread.start();
        enc = new Handler(encThread.getLooper());
        for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
            pipelines.put(role, new CameraPipeline(role, cameraManager, cam, enc));
        }
        gps = new GpsSource(this);
        applyRotation(DvrSettings.load(this));
        applyOverlay(DvrSettings.load(this));
        DvrSettings.prefs(this).registerOnSharedPreferenceChangeListener(overlayPrefsListener);
        overlay = new ReverseOverlay(this);
        cameraManager.registerAvailabilityCallback(availCb, cam);
        refreshAssignments();
        uploader = new UploadWorker(this, () -> store);
        uploader.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        // A null intent is a sticky restart after the process was killed mid-recording.
        boolean resume = intent == null && DvrSettings.prefs(this).getBoolean(PREF_RECORDING, false);
        if (ACTION_START.equals(action) || resume) {
            if (!startRecording()) {
                // startForegroundService() callers must reach startForeground() or the app is killed.
                try {
                    goForeground();
                } catch (RuntimeException ignored) {
                }
                updateForeground();
            }
        } else if (ACTION_REVERSE_ON.equals(action)) {
            if (!setReverse(true)) {
                try {
                    goForeground();
                } catch (RuntimeException ignored) {
                }
                updateForeground();
            }
        } else if (ACTION_SHOW_OVERLAY.equals(action)) {
            main.removeCallbacks(hideOverlayTask);
            if (!showOverlay(DvrSettings.load(this).reverseLayout)) {
                try {
                    goForeground();
                } catch (RuntimeException ignored) {
                }
                updateForeground();
            }
        } else if (ACTION_REVERSE_OFF.equals(action)) {
            setReverse(false);
            if (!overlay.isShown()) updateForeground();
        } else if (ACTION_STOP.equals(action)) {
            stopRecording();
        } else if (ACTION_LOCK.equals(action)) {
            lockClip();
        }
        return recording ? START_STICKY : START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        bound = true;
        return binder;
    }

    @Override
    public void onRebind(Intent intent) {
        bound = true;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        bound = false;
        stateListener = null;
        reverseListener = null;
        if (!recording && !overlay.isShown()) stopSelf();
        return true;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        uploader.stop();
        DvrSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(overlayPrefsListener);
        gps.stop();
        main.removeCallbacks(refreshTask);
        main.removeCallbacks(hideOverlayTask);
        main.removeCallbacks(regrantTask);
        main.removeCallbacks(regrantBackupTask);
        overlay.hide();
        cameraManager.unregisterAvailabilityCallback(availCb);
        final HandlerThread ct = camThread;
        final HandlerThread et = encThread;
        // Quit the encoder thread only after the pipelines have queued their segment finalisers on it.
        cam.post(() -> {
            for (CameraPipeline p : pipelines.values()) p.releaseNow();
            et.quitSafely();
            ct.quitSafely();
        });
    }

    CameraPipeline pipeline(CameraInfoModel.Role role) {
        return pipelines.get(role);
    }

    boolean isRecording() {
        return recording;
    }

    void setStateListener(StateListener l) {
        stateListener = l;
        if (l != null) l.onDvrState(recording);
    }

    /**
     * Hands the video overlay settings to every camera, and runs GPS for as long as the speed
     * is shown or clips carry drive data. The overlay is on the previews too, so this does not
     * wait for recording.
     */
    private void applyOverlay(DvrSettings s) {
        boolean wantSpeed = s.stampSpeed != VideoStamp.SPEED_OFF;
        boolean hadLocation = usingLocation;
        if (s.wantsGps()) {
            usingLocation = gps.start();
        } else {
            gps.stop();
            usingLocation = false;
        }
        for (CameraPipeline p : pipelines.values()) p.setOverlay(s, wantSpeed ? gps : null);
        // The foreground service has to declare location before it can use it in the background.
        if (recording && usingLocation != hadLocation) updateForeground();
    }

    private void applyRotation(DvrSettings s) {
        for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
            pipelines.get(role).setRotation(s.rotation(role));
        }
    }

    /** Pushes the saved role → camera mapping to the pipelines and retries any that are down. */
    void refreshAssignments() {
        // Also picks up a location permission granted since the last look.
        applyOverlay(DvrSettings.load(this));
        List<CameraInfoModel.CamEntry> available = CameraInfoModel.enumerate(cameraManager);
        for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
            pipelines.get(role).setCameraId(CameraInfoModel.getAssignedCamera(this, role, available));
        }
    }

    boolean startRecording() {
        if (recording) return true;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Not recording: CAMERA permission missing");
            return false;
        }
        try {
            goForeground();
        } catch (RuntimeException e) {
            Log.e(TAG, "Not recording: foreground start refused", e);
            return false;
        }
        DvrSettings settings = DvrSettings.load(this);
        long quota = (long) settings.quotaGb << 30;
        applyOverlay(settings);
        TeslaSei.Source driveData = settings.driveData ? new DriveData(() -> gps.fix(GpsSource.STALE_MS), () -> reverse) : null;
        RecordingSession session;
        if (settings.teslaCam) {
            store = null;
            tesla = new TeslaCamStore(settings.storageDir(this), quota, DvrSettings.cycleClips(settings.segmentMinutes));
            // Clips cut off by the last power loss are finished before this run's own.
            tesla.recover();
            session = new RecordingSession(settings, tesla,
                SegmentClock.onHandler(enc, tesla, settings.segmentMinutes * 60_000L), driveData);
        } else {
            tesla = null;
            store = new ClipStore(settings.storageDir(this), quota);
            session = new RecordingSession(settings, store, driveData);
        }
        Log.i(TAG, "Recording to " + settings.storageDir(this) + (settings.teslaCam ? " (TeslaCam layout)" : ""));
        recording = true;
        DvrSettings.prefs(this).edit().putBoolean(PREF_RECORDING, true).apply();
        for (CameraPipeline p : pipelines.values()) p.setRecording(true, session);
        updateForeground();
        notifyState();
        return true;
    }

    void stopRecording() {
        if (!recording) return;
        recording = false;
        DvrSettings.prefs(this).edit().putBoolean(PREF_RECORDING, false).apply();
        for (CameraPipeline p : pipelines.values()) p.setRecording(false, null);
        notifyState();
        updateForeground();
    }

    /** The DVR screen, while it is in front, shows reverse itself instead of the overlay. */
    void setReverseListener(ReverseListener l) {
        boolean handoff = l == null && reverseListener != null && reverse && !overlay.isShown();
        reverseListener = l;
        if (handoff) {
            DvrSettings s = DvrSettings.load(this);
            if (s.reverseOverlay) showOverlay(s.reverseLayout);
        }
    }

    private void confirmReverseShown() {
        if (!reverse || reverseConfirmed) return;
        if (!overlay.isShown() && reverseListener == null) return;
        reverseConfirmed = true;
        sendBroadcast(new Intent(ACTION_REVERSE_SHOWN));
    }

    /** Reverse gear changed. Returns false if nothing of ours is showing it. */
    boolean setReverse(boolean on) {
        main.removeCallbacks(hideOverlayTask);
        DvrSettings s = DvrSettings.load(this);
        CameraPipeline rear = pipelines.get(CameraInfoModel.Role.REAR);
        reverse = on;
        if (on) {
            reverseConfirmed = false;
            rear.addListener(rearWatch);
        } else {
            rear.removeListener(rearWatch);
        }
        if (reverseListener != null && !overlay.isShown()) {
            reverseListener.onReverse(on);
            // No overlay, so the caller still has to settle the foreground state itself.
            return false;
        }
        if (!on) {
            // Keep the view up briefly so a quick shuffle between R and D doesn't flicker it.
            if (overlay.isShown()) main.postDelayed(hideOverlayTask, s.reverseHoldSeconds * 1000L);
            return true;
        }
        return s.reverseOverlay && showOverlay(s.reverseLayout);
    }

    boolean showOverlay(int layout) {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay not shown: draw-over-apps permission missing");
            return false;
        }
        try {
            goForeground();
            main.removeCallbacks(regrantTask);
            main.removeCallbacks(regrantBackupTask);
            // Ask as soon as the window draws; the later attempt covers a grant that lags behind it.
            overlay.show(layout, () -> main.postDelayed(regrantTask, 60));
            main.postDelayed(regrantBackupTask, 350);
            return true;
        } catch (RuntimeException e) {
            Log.e(TAG, "Overlay failed", e);
            updateForeground();
            return false;
        }
    }

    private void regrantCameraAccess() {
        if (!overlay.isShown()) return;
        updateForeground();
        for (CameraPipeline p : pipelines.values()) p.retryNow();
    }

    void hideOverlay() {
        main.removeCallbacks(hideOverlayTask);
        overlay.hide();
        updateForeground();
    }

    /** Foreground while recording or showing the overlay; otherwise step down and stop if unused. */
    private void updateForeground() {
        if (recording || overlay.isShown()) {
            try {
                goForeground();
            } catch (RuntimeException e) {
                Log.w(TAG, "Foreground refresh failed", e);
            }
            return;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (!bound) stopSelf();
    }

    // As on a Tesla, the front camera's view, else the next camera with a picture.
    private static final CameraInfoModel.Role[] THUMB_ORDER = {
        CameraInfoModel.Role.FRONT, CameraInfoModel.Role.REAR, CameraInfoModel.Role.LEFT, CameraInfoModel.Role.RIGHT,
    };
    private static final int THUMB_WIDTH = 320;

    /** Tries the cameras in THUMB_ORDER from index next until one gives a picture. */
    private void saveThumb(TeslaCamStore store, File event, int next) {
        if (next >= THUMB_ORDER.length) {
            Log.i(TAG, "No camera picture for the thumbnail of " + event.getName());
            return;
        }
        pipelines.get(THUMB_ORDER[next]).snapshot(THUMB_WIDTH, still -> {
            if (still == null) {
                saveThumb(store, event, next + 1);
                return;
            }
            // PNG encoding takes a moment; keep it off the GL thread, which feeds the encoder.
            enc.post(() -> {
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                still.compress(Bitmap.CompressFormat.PNG, 100, png);
                still.recycle();
                store.writeThumb(event, png.toByteArray());
            });
        });
    }

    void lockClip() {
        if (recording && tesla != null) {
            File event = tesla.lockEvent(System.currentTimeMillis(), TeslaCamStore.REASON_MANUAL, "0",
                // The last fix within two minutes, which covers a short GPS dropout.
                gps.fix(120_000));
            if (event != null) saveThumb(tesla, event, 0);
            return;
        }
        for (CameraPipeline p : pipelines.values()) p.lockClip();
    }

    private void notifyState() {
        if (stateListener != null) stateListener.onDvrState(recording);
    }

    private void goForeground() {
        // Started as well as foreground, so unbinding the activity can't destroy the service.
        try {
            startService(new Intent(this, DashcamService.class));
        } catch (RuntimeException ignored) {
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(
            new NotificationChannel(CHANNEL, "DVR recording", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_busy)
            .setContentTitle(recording ? "WK2 Dashcam recording" : "WK2 Dashcam live view")
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
            .addAction(new Notification.Action.Builder(null, "Lock clip", serviceIntent(1, ACTION_LOCK)).build())
            .addAction(new Notification.Action.Builder(null, "Stop", serviceIntent(2, ACTION_STOP)).build())
            .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (usingLocation) {
                try {
                    startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                    return;
                } catch (RuntimeException e) {
                    // The speed readout is not worth the recording; carry on with the camera alone.
                    Log.w(TAG, "Location refused for the foreground service, speed overlay will show no reading", e);
                    usingLocation = false;
                }
            }
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private PendingIntent serviceIntent(int requestCode, String action) {
        return PendingIntent.getService(this, requestCode,
            new Intent(this, DashcamService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE);
    }
}
