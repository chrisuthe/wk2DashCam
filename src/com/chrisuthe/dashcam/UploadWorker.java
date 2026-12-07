package com.chrisuthe.dashcam;

import android.content.Context;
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
        public void onUploading(File clip) {
            setStatus("Uploading " + clip.getName());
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
        handler.removeCallbacks(passTask);
        thread.quitSafely();
    }

    private void runPass() {
        if (stopped) return;
        long next = IDLE_MS;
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
                if (r.uploaded > 0) {
                    lastUpload = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
                    Log.i(TAG, "Uploaded " + r.uploaded + " clip(s), " + r.pending + " pending");
                }
                setStatus((r.pending > 0 ? r.pending + " pending" : "Up to date")
                    + (lastUpload != null ? " · last upload " + lastUpload : ""));
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Upload failed: " + e);
                setStatus("Failed: " + e.getMessage());
                next = backoffMs;
                backoffMs = Math.min(backoffMs * 2, MAX_BACKOFF_MS);
            }
        }
        if (!stopped) handler.postDelayed(passTask, next);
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
}
