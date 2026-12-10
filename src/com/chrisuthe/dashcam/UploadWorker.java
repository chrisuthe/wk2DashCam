package com.chrisuthe.dashcam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.function.Supplier;

/** Runs upload passes on its own thread for as long as the service is alive. */
final class UploadWorker {
    private static final String TAG = "WK2Dashcam";
    static final String PREF_STATUS = "upload_status";
    static final String CHANNEL = "upload";
    static final int NOTIFICATION_ID = 2;
    private static final long FIRST_PASS_MS = 5_000;
    private static final long IDLE_MS = 30_000;
    private static final long MAX_BACKOFF_MS = 600_000;

    private final Context ctx;
    private final Supplier<ClipStore> store;
    private final Runnable passTask = this::runPass;
    private HandlerThread thread;
    private Handler handler;
    private volatile boolean stopped;
    private long backoffMs = IDLE_MS;
    private String status;
    private String lastUpload;
    private boolean channelCreated;
    private boolean notifyingProgress;
    private boolean uploadedInPass;

    private final ClipUploader.Gate gate = new ClipUploader.Gate() {
        @Override
        public boolean cancelled() {
            return stopped;
        }

        @Override
        public boolean isActive(File clip) {
            ClipStore s = store.get();
            return s != null && s.isActive(clip);
        }

        @Override
        public void onUploading(File clip, int done, int total) {
            uploadedInPass = true;
            setStatus("Uploading " + clip.getName());
            notifyUploading(clip, done, total);
        }
    };

    /** store supplies the recorder's current ClipStore, or null when nothing has recorded yet. */
    UploadWorker(Context ctx, Supplier<ClipStore> store) {
        this.ctx = ctx;
        this.store = store;
    }

    void start() {
        thread = new HandlerThread("WK2DashcamUp");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.postDelayed(passTask, FIRST_PASS_MS);
    }

    /** An upload in flight ends at its next chunk; the server keeps what it has for a resume. */
    void stop() {
        stopped = true;
        if (handler != null) handler.removeCallbacks(passTask);
        if (thread != null) thread.quitSafely();
        cancelProgressNotification();
    }

    void runPass() {
        if (stopped) return;
        long next = IDLE_MS;
        uploadedInPass = false;
        DvrSettings s = DvrSettings.load(ctx);
        if (s.uploadMode == DvrSettings.UPLOAD_OFF) {
            setStatus("Off");
        } else if (s.uploadUrl.isEmpty() || s.uploadToken.isEmpty()) {
            setStatus("Set the server URL and token");
        } else if (!networkOk(s.uploadAnyNetwork)) {
            setStatus(s.uploadAnyNetwork ? "Waiting for a network" : "Waiting for an unmetered network");
        } else {
            try {
                ClipUploader up = new ClipUploader(s.uploadUrl, s.uploadToken, s.storageDir(ctx));
                boolean all = s.uploadMode == DvrSettings.UPLOAD_ALL;
                // Each layout uploads only its own clips; the other's stay where they are.
                ClipUploader.Result r = s.teslaCam ? up.passTeslaCam(all, gate) : up.pass(all, gate);
                backoffMs = IDLE_MS;
                if (r.uploaded > 0 || uploadedInPass) {
                    lastUpload = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
                    if (r.uploaded > 0) {
                        Log.i(TAG, "Uploaded " + r.uploaded + " clip(s), " + r.pending + " pending");
                    }
                    if (r.pending == 0) {
                        notifyDone(r.uploaded);
                    } else {
                        cancelProgressNotification();
                    }
                }
                setStatus((r.pending > 0 ? r.pending + " pending" : "Up to date")
                    + (lastUpload != null ? " · last upload " + lastUpload : ""));
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Upload failed: " + e);
                cancelProgressNotification();
                setStatus("Failed: " + e.getMessage());
                next = backoffMs;
                backoffMs = Math.min(backoffMs * 2, MAX_BACKOFF_MS);
            }
        }
        if (!stopped && handler != null) handler.postDelayed(passTask, next);
    }

    private boolean networkOk(boolean anyNetwork) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false;
        return anyNetwork || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    /** Stored in prefs so the settings screen can show it without binding to the service. */
    private void setStatus(String s) {
        if (s.equals(status)) return;
        status = s;
        DvrSettings.prefs(ctx).edit().putString(PREF_STATUS, s).apply();
    }

    private synchronized void notifyUploading(File clip, int done, int total) {
        if (stopped) return;
        NotificationManager nm = notificationManager();
        if (nm == null) return;
        String title = total > 1
            ? "Uploading clips (" + (done + 1) + "/" + total + ")"
            : "Uploading clip";
        Notification n = new Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(clip.getName())
            .setProgress(total, done, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .build();
        notifyingProgress = true;
        nm.notify(NOTIFICATION_ID, n);
    }

    private synchronized void notifyDone(int uploaded) {
        if (stopped) return;
        NotificationManager nm = notificationManager();
        if (nm == null) return;
        String detail = uploaded == 1 ? "1 clip uploaded"
            : uploaded > 1 ? uploaded + " clips uploaded"
            : "Up to date";
        if (lastUpload != null) detail += " · " + lastUpload;
        Notification n = new Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("All clips uploaded")
            .setContentText(detail)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build();
        notifyingProgress = false;
        nm.notify(NOTIFICATION_ID, n);
    }

    private synchronized void cancelProgressNotification() {
        if (!notifyingProgress) return;
        notifyingProgress = false;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
    }

    private NotificationManager notificationManager() {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return null;
        if (!channelCreated) {
            nm.createNotificationChannel(
                new NotificationChannel(CHANNEL, "Clip uploads", NotificationManager.IMPORTANCE_LOW));
            channelCreated = true;
        }
        return nm;
    }

    private PendingIntent openAppIntent() {
        return PendingIntent.getActivity(ctx, NOTIFICATION_ID,
            new Intent(ctx, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    }
}
