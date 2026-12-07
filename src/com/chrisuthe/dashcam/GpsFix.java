package com.chrisuthe.dashcam;

/** One GPS reading. Times are on the elapsed-realtime clock, so they survive wall-clock changes. */
final class GpsFix {
    final double latDeg;
    final double lonDeg;
    /** NaN when the receiver gave none. */
    final float speedMps;
    /** Degrees clockwise from true north, or NaN when the receiver gave none. */
    final float headingDeg;
    final long atMs;

    GpsFix(double latDeg, double lonDeg, float speedMps, float headingDeg, long atMs) {
        this.latDeg = latDeg;
        this.lonDeg = lonDeg;
        this.speedMps = speedMps;
        this.headingDeg = headingDeg;
        this.atMs = atMs;
    }

    /** The fix if it is no older than maxAgeMs at nowMs, else null. */
    static GpsFix within(GpsFix fix, long nowMs, long maxAgeMs) {
        if (fix == null) return null;
        long age = nowMs - fix.atMs;
        return age >= 0 && age <= maxAgeMs ? fix : null;
    }
}
