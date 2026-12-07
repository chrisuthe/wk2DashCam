package com.chrisuthe.dashcam;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/** Road speed from GPS, for the video overlay. Started and stopped on the main thread, read from any. */
final class SpeedSource implements LocationListener, VideoStamp.SpeedReader {
    private static final String TAG = "WK2Dashcam";
    /** GPS reports once a second; past this the last fix says nothing about now. */
    static final long STALE_MS = 3000;

    private final Context ctx;
    private boolean listening;
    private boolean warned;
    private volatile float lastMps = Float.NaN;
    private volatile long lastAtMs;

    SpeedSource(Context ctx) {
        this.ctx = ctx;
    }

    static boolean permitted(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** False when there is no permission or no GPS; the overlay then shows no reading. */
    boolean start() {
        if (listening) return true;
        if (!permitted(ctx)) {
            // start() is retried on every refresh until the permission turns up.
            if (!warned) Log.w(TAG, "Speed overlay has no reading: location permission missing");
            warned = true;
            return false;
        }
        try {
            LocationManager lm = ctx.getSystemService(LocationManager.class);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
            listening = true;
        } catch (RuntimeException e) {
            if (!warned) Log.w(TAG, "Speed overlay has no reading: GPS unavailable", e);
            warned = true;
        }
        return listening;
    }

    void stop() {
        if (!listening) return;
        listening = false;
        lastMps = Float.NaN;
        try {
            ctx.getSystemService(LocationManager.class).removeUpdates(this);
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public float metersPerSecond() {
        return reading(lastMps, SystemClock.elapsedRealtime() - lastAtMs);
    }

    /** NaN once the fix is too old to trust. */
    static float reading(float mps, long ageMs) {
        return ageMs >= 0 && ageMs <= STALE_MS ? mps : Float.NaN;
    }

    @Override
    public void onLocationChanged(Location l) {
        lastMps = l.hasSpeed() ? l.getSpeed() : Float.NaN;
        lastAtMs = l.getElapsedRealtimeNanos() / 1_000_000L;
    }

    @Override
    public void onProviderDisabled(String provider) {
        lastMps = Float.NaN;
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    // Abstract before API 29, and this builds down to 28.
    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }
}
