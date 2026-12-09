package com.chrisuthe.dashcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Covers the retention window and its pairing with the segment length.
 *
 * The pairing is the subtle part: a cycle that is not a multiple of the segment
 * would cut a clip mid-file, so every offered option has to divide evenly.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class DvrSettingsTest {

    private Context ctx;

    @Before
    public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        for (int which = 0; which <= DvrSettings.REVERSE_HOLD; which++) {
            DvrSettings.prefs(ctx).edit().remove(keyFor(which)).apply();
        }
    }

    /** Keys are private to DvrSettings, so reach them by name for cleanup. */
    private static String keyFor(int which) {
        switch (which) {
            case DvrSettings.SEGMENT: return "dvr_segment_min";
            case DvrSettings.CODEC: return "dvr_hevc";
            case DvrSettings.STORAGE: return "dvr_storage_index";
            case DvrSettings.QUOTA: return "dvr_quota_gb";
            case DvrSettings.AUTOSTART: return "dvr_autostart";
            case DvrSettings.REVERSE: return "reverse_overlay";
            case DvrSettings.REVERSE_LAYOUT: return "reverse_layout";
            default: return "reverse_hold_s";
        }
    }

    // --- the invariant that matters --------------------------------------

    /**
     * The invariant the retention logic depends on: whatever the user asks for, the
     * window applied is a whole number of clips, so a retained clip is never partial.
     */
    @Test
    public void effectiveWindowIsAlwaysAWholeNumberOfClips() {
        for (int mins : DvrSettings.SEGMENT_MINUTES) {
            for (int requested : DvrSettings.CYCLE_SECONDS) {
                int segSecs = mins * 60;
                int effective = DvrSettings.effectiveCycleSeconds(requested, mins);
                assertTrue("effective " + effective + "s must be a multiple of " + segSecs + "s",
                        effective % segSecs == 0);
                assertTrue("must retain at least what was asked for",
                        effective >= requested);
            }
        }
    }

    /** A request shorter than one clip still keeps that whole clip, not a fragment. */
    @Test
    public void shortRequestRoundsUpToOneClip() {
        assertEquals(60, DvrSettings.effectiveCycleSeconds(30, 1));
        assertEquals(300, DvrSettings.effectiveCycleSeconds(60, 5));
    }

    @Test
    public void wholeClipRequestIsUnchanged() {
        assertEquals(180, DvrSettings.effectiveCycleSeconds(180, 3));
        assertEquals(600, DvrSettings.effectiveCycleSeconds(600, 5));
    }

    @Test
    public void nonsenseInputsFallBackRatherThanZero() {
        assertEquals(0, DvrSettings.effectiveCycleSeconds(30, 0));
        assertEquals(60, DvrSettings.effectiveCycleSeconds(-5, 1));
    }

    @Test
    public void cycleSecondsCoversEachSegmentChoice() {
        assertEquals(3 * 3600, DvrSettings.cycleSeconds(1));
        assertEquals(6 * 3600, DvrSettings.cycleSeconds(3));
        assertEquals(12 * 3600, DvrSettings.cycleSeconds(5));
    }

    /** Every pairing keeps at least a few hours of footage per camera. */
    @Test
    public void everySegmentChoiceKeepsHoursOfFootage() {
        assertEquals(180, DvrSettings.cycleClips(1));
        assertEquals(120, DvrSettings.cycleClips(3));
        assertEquals(144, DvrSettings.cycleClips(5));
        assertEquals(0, DvrSettings.cycleClips(0));
        for (int mins : DvrSettings.SEGMENT_MINUTES) {
            assertTrue(DvrSettings.cycleClips(mins) * mins >= 180);
        }
    }

    /** A segment length from an older build must not produce a zero-length window. */
    @Test
    public void unknownSegmentFallsBackToShortestCycle() {
        assertEquals(DvrSettings.CYCLE_SECONDS[0], DvrSettings.cycleSeconds(7));
    }

    // --- cycling the setting ---------------------------------------------

    @Test
    public void segmentAndCycleMoveTogether() {
        DvrSettings.cycle(ctx, DvrSettings.SEGMENT);   // 1 -> 3
        DvrSettings s = DvrSettings.load(ctx);
        assertEquals(3, s.segmentMinutes);
        assertEquals(6 * 3600, DvrSettings.cycleSeconds(s.segmentMinutes));

        DvrSettings.cycle(ctx, DvrSettings.SEGMENT);   // 3 -> 5
        s = DvrSettings.load(ctx);
        assertEquals(5, s.segmentMinutes);
        assertEquals(12 * 3600, DvrSettings.cycleSeconds(s.segmentMinutes));
    }

    @Test
    public void segmentCycleWrapsBackToTheStart() {
        for (int i = 0; i < DvrSettings.SEGMENT_MINUTES.length; i++) {
            DvrSettings.cycle(ctx, DvrSettings.SEGMENT);
        }
        assertEquals(DvrSettings.SEGMENT_MINUTES[0], DvrSettings.load(ctx).segmentMinutes);
    }

    @Test
    public void persistedCycleMatchesTheSegment() {
        DvrSettings.cycle(ctx, DvrSettings.SEGMENT);
        DvrSettings s = DvrSettings.load(ctx);
        assertEquals(DvrSettings.cycleSeconds(s.segmentMinutes),
                DvrSettings.prefs(ctx).getInt("dvr_cycle_s", -1));
    }

    @Test
    public void teslaCamFormatIsOffUntilToggled() {
        DvrSettings.prefs(ctx).edit().remove("dvr_teslacam").apply();
        assertEquals(false, DvrSettings.load(ctx).teslaCam);
        DvrSettings.cycle(ctx, DvrSettings.TESLACAM);
        assertEquals(true, DvrSettings.load(ctx).teslaCam);
        DvrSettings.cycle(ctx, DvrSettings.TESLACAM);
        assertEquals(false, DvrSettings.load(ctx).teslaCam);
    }

    // --- indexOf, the helper the pairing leans on ------------------------

    @Test
    public void indexOfFindsEachOption() {
        assertEquals(0, DvrSettings.indexOf(DvrSettings.SEGMENT_MINUTES, 1));
        assertEquals(2, DvrSettings.indexOf(DvrSettings.SEGMENT_MINUTES, 5));
        assertEquals(-1, DvrSettings.indexOf(DvrSettings.SEGMENT_MINUTES, 4));
    }

    @Test
    public void videoStampIsOffUntilTurnedOnAndWalksEveryCorner() {
        DvrSettings.prefs(ctx).edit().remove("stamp_time").remove("stamp_position").apply();
        assertTrue(!DvrSettings.load(ctx).stampTime);
        assertEquals(VideoStamp.BOTTOM_LEFT, DvrSettings.load(ctx).stampPosition);

        DvrSettings.cycle(ctx, DvrSettings.STAMP_TIME);
        assertTrue(DvrSettings.load(ctx).stampTime);
        for (int i = 1; i <= VideoStamp.POSITION_NAMES.length; i++) {
            DvrSettings.cycle(ctx, DvrSettings.STAMP_POSITION);
            assertEquals(i % VideoStamp.POSITION_NAMES.length, DvrSettings.load(ctx).stampPosition);
        }
    }

    @Test
    public void stampSpeedIsOffByDefaultAndWalksTheUnits() {
        DvrSettings.prefs(ctx).edit().remove("stamp_speed").apply();
        assertEquals(VideoStamp.SPEED_OFF, DvrSettings.load(ctx).stampSpeed);
        DvrSettings.cycle(ctx, DvrSettings.STAMP_SPEED);
        assertEquals(VideoStamp.SPEED_MPH, DvrSettings.load(ctx).stampSpeed);
        DvrSettings.cycle(ctx, DvrSettings.STAMP_SPEED);
        assertEquals(VideoStamp.SPEED_KMH, DvrSettings.load(ctx).stampSpeed);
        DvrSettings.cycle(ctx, DvrSettings.STAMP_SPEED);
        assertEquals(VideoStamp.SPEED_OFF, DvrSettings.load(ctx).stampSpeed);
        DvrSettings.prefs(ctx).edit().putInt("stamp_speed", 7).apply();
        assertEquals(VideoStamp.SPEED_OFF, DvrSettings.load(ctx).stampSpeed);
        DvrSettings.prefs(ctx).edit().remove("stamp_speed").apply();
    }

    @Test
    public void driveDataIsOffUntilTurnedOnAndNeedsGps() {
        DvrSettings.prefs(ctx).edit().remove("dvr_drive_data").remove("stamp_speed").apply();
        assertFalse(DvrSettings.load(ctx).driveData);
        assertFalse(DvrSettings.load(ctx).wantsGps());
        DvrSettings.cycle(ctx, DvrSettings.DRIVE_DATA);
        assertTrue(DvrSettings.load(ctx).driveData);
        assertTrue(DvrSettings.load(ctx).wantsGps());
        DvrSettings.cycle(ctx, DvrSettings.DRIVE_DATA);
        assertFalse(DvrSettings.load(ctx).driveData);
        DvrSettings.cycle(ctx, DvrSettings.STAMP_SPEED);
        assertTrue("the speed overlay needs it too", DvrSettings.load(ctx).wantsGps());
        DvrSettings.prefs(ctx).edit().remove("stamp_speed").apply();
    }

    @Test
    public void storedStampPositionOutOfRangeFallsBack() {
        DvrSettings.prefs(ctx).edit().putInt("stamp_position", 9).apply();
        assertEquals(VideoStamp.BOTTOM_LEFT, DvrSettings.load(ctx).stampPosition);
        DvrSettings.prefs(ctx).edit().remove("stamp_position").apply();
    }

    @Test
    public void rotationTurnsEachCameraByQuarterTurnsOnItsOwn() {
        DvrSettings.prefs(ctx).edit().remove("rotation_FRONT").remove("rotation_REAR").apply();
        assertEquals(0, DvrSettings.load(ctx).rotation(CameraInfoModel.Role.FRONT));
        for (int degrees : new int[]{90, 180, 270, 0}) {
            DvrSettings.cycle(ctx, DvrSettings.ROTATE_FRONT);
            assertEquals(degrees, DvrSettings.load(ctx).rotation(CameraInfoModel.Role.FRONT));
            assertEquals(0, DvrSettings.load(ctx).rotation(CameraInfoModel.Role.REAR));
        }
        // Anything else stored would leave the encoder sized for the wrong shape.
        DvrSettings.prefs(ctx).edit().putInt("rotation_REAR", 45).apply();
        assertEquals(0, DvrSettings.load(ctx).rotation(CameraInfoModel.Role.REAR));
        DvrSettings.prefs(ctx).edit().remove("rotation_REAR").apply();
    }
}
