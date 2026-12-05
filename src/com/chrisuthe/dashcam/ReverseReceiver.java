package com.chrisuthe.dashcam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.util.Log;

/** Reverse gear on/off, broadcast by the SyuBridge hook inside com.syu.ms. */
public class ReverseReceiver extends BroadcastReceiver {
    private static final String TAG = "WK2Dashcam";
    static final String ACTION = "com.chrisuthe.dashcam.REVERSE";
    static final String EXTRA_ON = "on";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!ACTION.equals(intent.getAction())) return;
        boolean on = intent.getBooleanExtra(EXTRA_ON, false);
        Log.i(TAG, "Reverse " + (on ? "ON" : "OFF"));
        Intent svc = new Intent(ctx, DashcamService.class)
            .setAction(on ? DashcamService.ACTION_REVERSE_ON : DashcamService.ACTION_REVERSE_OFF);
        try {
            if (on) {
                if (!DvrSettings.load(ctx).reverseOverlay || !Settings.canDrawOverlays(ctx)) return;
                ctx.startForegroundService(svc);
            } else {
                // Only deliverable while the service is already up, which is the only time it matters.
                ctx.startService(svc);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not deliver reverse " + (on ? "ON" : "OFF") + ": " + e.getMessage());
        }
    }
}
