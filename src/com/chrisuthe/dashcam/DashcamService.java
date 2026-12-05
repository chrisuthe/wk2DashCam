package com.chrisuthe.dashcam;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.camera2.CameraManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Owns every camera so recording carries on with the UI in the background or the screen off. */
public class DashcamService extends Service {
    private static final String TAG = "WK2Dashcam";
    static final String ACTION_START = "com.chrisuthe.dashcam.START_RECORDING";
    static final String ACTION_STOP = "com.chrisuthe.dashcam.STOP_RECORDING";
    static final String ACTION_LOCK = "com.chrisuthe.dashcam.LOCK_CLIP";
    private static final String CHANNEL = "dvr";
    private static final int NOTIFICATION_ID = 1;
    private static final String PREF_RECORDING = "dvr_recording_wanted";

    interface StateListener {
        void onDvrState(boolean recording);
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

    private CameraManager cameraManager;
    private HandlerThread camThread;
    private HandlerThread encThread;
    private Handler cam;
    private boolean bound;
    private boolean recording;
    private StateListener stateListener;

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
        Handler enc = new Handler(encThread.getLooper());
        for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
            pipelines.put(role, new CameraPipeline(role, cameraManager, cam, enc));
        }
        cameraManager.registerAvailabilityCallback(availCb, cam);
        refreshAssignments();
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
                stopForeground(STOP_FOREGROUND_REMOVE);
                if (!bound) stopSelf();
            }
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
        if (!recording) stopSelf();
        return true;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(refreshTask);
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

    /** Pushes the saved role → camera mapping to the pipelines and retries any that are down. */
    void refreshAssignments() {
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
        ClipStore store = new ClipStore(settings.storageDir(this), (long) settings.quotaGb << 30);
        Log.i(TAG, "Recording to " + settings.storageDir(this));
        recording = true;
        DvrSettings.prefs(this).edit().putBoolean(PREF_RECORDING, true).apply();
        for (CameraPipeline p : pipelines.values()) p.setRecording(true, settings, store);
        notifyState();
        return true;
    }

    void stopRecording() {
        if (!recording) return;
        recording = false;
        DvrSettings.prefs(this).edit().putBoolean(PREF_RECORDING, false).apply();
        for (CameraPipeline p : pipelines.values()) p.setRecording(false, null, null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        notifyState();
        if (!bound) stopSelf();
    }

    void lockClip() {
        for (CameraPipeline p : pipelines.values()) p.lockClip();
    }

    private void notifyState() {
        if (stateListener != null) stateListener.onDvrState(recording);
    }

    private void goForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(
            new NotificationChannel(CHANNEL, "DVR recording", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_busy)
            .setContentTitle("WK2 Dashcam recording")
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
            .addAction(new Notification.Action.Builder(null, "Lock clip", serviceIntent(1, ACTION_LOCK)).build())
            .addAction(new Notification.Action.Builder(null, "Stop", serviceIntent(2, ACTION_STOP)).build())
            .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
