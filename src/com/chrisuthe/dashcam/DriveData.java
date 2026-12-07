package com.chrisuthe.dashcam;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Builds each frame's Tesla SEI from the latest GPS fix and the reverse signal. Frames
 * without a fresh fix carry nothing: a missing position would otherwise read as 0, 0.
 */
final class DriveData implements TeslaSei.Source {
    private final Supplier<GpsFix> freshFix;
    private final BooleanSupplier reversing;
    // The fix changes once a second, so the same NAL serves every frame until then.
    private GpsFix builtFor;
    private int builtGear = -1;
    private byte[] built;

    /** freshFix gives the current fix, or null when there is none recent enough to trust. */
    DriveData(Supplier<GpsFix> freshFix, BooleanSupplier reversing) {
        this.freshFix = freshFix;
        this.reversing = reversing;
    }

    @Override
    public synchronized byte[] nalForFrame() {
        GpsFix fix = freshFix.get();
        if (fix == null) return null;
        // The truck says when it is in reverse, but not park from drive.
        int gear = reversing.getAsBoolean() ? TeslaSei.GEAR_REVERSE : TeslaSei.GEAR_DRIVE;
        if (fix != builtFor || gear != builtGear) {
            built = TeslaSei.nal(TeslaSei.metadata(gear, fix.speedMps, fix.latDeg, fix.lonDeg, fix.headingDeg));
            builtFor = fix;
            builtGear = gear;
        }
        return built;
    }
}
