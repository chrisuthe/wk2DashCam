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

/**
 * GPS for the speed overlay, the drive data in clips and the place of a saved event.
 * Started and stopped on the main thread, read from any.
 */
final class GpsSource implements LocationListener, VideoStamp.SpeedReader {
    private static final String TAG = "WK2Dashcam";
    /** GPS reports once a second; past this the last fix says nothing about now. */
    static final long STALE_MS = 3000;

    private final Context ctx;
    private boolean listening;
    private boolean warned;
    private volatile GpsFix last;

    GpsSource(Context ctx) {
        this.ctx = ctx;
    }

    static boolean permitted(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** False when there is no permission or no GPS; readers then get no fix. */
    boolean start() {
        if (listening) return true;
        if (!permitted(ctx)) {
            // start() is retried on every refresh until the permission turns up.
            if (!warned) Log.w(TAG, "No GPS: location permission missing");
            warned = true;
            return false;
        }
        try {
            LocationManager lm = ctx.getSystemService(LocationManager.class);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
            listening = true;
        } catch (RuntimeException e) {
            if (!warned) Log.w(TAG, "No GPS: provider unavailable", e);
            warned = true;
        }
        return listening;
    }

    void stop() {
        if (!listening) return;
        listening = false;
        last = null;
        try {
            ctx.getSystemService(LocationManager.class).removeUpdates(this);
        } catch (RuntimeException ignored) {
        }
    }

    /** The latest fix if it is no older than maxAgeMs, else null. */
    GpsFix fix(long maxAgeMs) {
        return GpsFix.within(last, SystemClock.elapsedRealtime(), maxAgeMs);
    }

    @Override
    public float metersPerSecond() {
        GpsFix f = fix(STALE_MS);
        return f != null ? f.speedMps : Float.NaN;
    }

    @Override
    public void onLocationChanged(Location l) {
        last = new GpsFix(l.getLatitude(), l.getLongitude(),
            l.hasSpeed() ? l.getSpeed() : Float.NaN,
            l.hasBearing() ? l.getBearing() : Float.NaN,
            l.getElapsedRealtimeNanos() / 1_000_000L);
    }

    @Override
    public void onProviderDisabled(String provider) {
        last = null;
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    // Abstract before API 29, and this builds down to 28.
    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }
}
