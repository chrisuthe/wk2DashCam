package com.chrisuthe.dashcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.TimeZone;

/** Real text rendering, which needs API 26 or later, so the bitmap checks see actual pixels. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 33)
public class VideoStampTest {
    private static final TimeZone CHICAGO = TimeZone.getTimeZone("America/Chicago");
    // 2026-12-07 21:37:05 UTC
    private static final long WHEN = 1796679425000L;

    private static VideoStamp stamp(int position, float pixelAspect) {
        return new VideoStamp(position, pixelAspect, CHICAGO, true, VideoStamp.SPEED_OFF, null);
    }

    private static VideoStamp speedStamp(boolean time, int unit, float[] mps) {
        return new VideoStamp(VideoStamp.BOTTOM_LEFT, 1f, CHICAGO, time, unit, () -> mps[0]);
    }

    @Test
    public void textIsLocalDateAndTime() {
        assertEquals("2026-12-07 15:37:05", stamp(VideoStamp.BOTTOM_LEFT, 1f).text(WHEN));
        assertEquals("2026-12-07 21:37:05",
            new VideoStamp(VideoStamp.BOTTOM_LEFT, 1f, TimeZone.getTimeZone("UTC"), true, VideoStamp.SPEED_OFF, null)
                .text(WHEN));
    }

    @Test
    public void textFollowsDaylightSaving() {
        // 2026-07-01 12:00:00 UTC is 07:00 CDT.
        assertEquals("2026-07-01 07:00:00", stamp(VideoStamp.BOTTOM_LEFT, 1f).text(1782907200000L));
    }

    @Test
    public void textSizeScalesWithThePictureButStaysLegible() {
        assertEquals(43, VideoStamp.textPx(1080));
        assertEquals(19, VideoStamp.textPx(480));
        assertEquals(16, VideoStamp.textPx(240));
    }

    @Test
    public void everyCornerStaysInsideThePicture() {
        for (int pos = 0; pos < VideoStamp.POSITION_NAMES.length; pos++) {
            for (int[] dim : new int[][]{{1920, 1080}, {720, 480}, {3840, 2160}, {320, 240}}) {
                float[] q = stamp(pos, 8f / 9f).quad(dim[0], dim[1], 500, 60);
                for (int i = 0; i < q.length; i += 4) {
                    assertTrue("x " + q[i], q[i] > -1f && q[i] < 1f);
                    assertTrue("y " + q[i + 1], q[i + 1] > -1f && q[i + 1] < 1f);
                }
            }
        }
    }

    @Test
    public void positionPicksTheCorner() {
        float[] bl = stamp(VideoStamp.BOTTOM_LEFT, 1f).quad(1920, 1080, 500, 60);
        float[] tr = stamp(VideoStamp.TOP_RIGHT, 1f).quad(1920, 1080, 500, 60);
        assertTrue(bl[4] < 0 && bl[1] < 0 && bl[9] < 0);
        assertTrue(tr[0] > 0 && tr[1] > 0 && tr[9] > 0);
        // Same margin from the left edge as from the right, and from the bottom as from the top.
        assertEquals(bl[0] + 1f, 1f - tr[4], 1e-5);
        assertEquals(bl[1] + 1f, 1f - tr[9], 1e-5);
    }

    @Test
    public void bitmapTopRowMapsToTheTopOfTheQuad() {
        float[] q = stamp(VideoStamp.TOP_LEFT, 1f).quad(1920, 1080, 500, 60);
        // Strip order: bottom-left, bottom-right, top-left, top-right; v is 0 on the bitmap's first row.
        assertTrue(q[9] > q[1]);
        assertEquals(1f, q[3], 0);
        assertEquals(0f, q[11], 0);
        assertEquals(0f, q[2], 0);
        assertEquals(1f, q[6], 0);
    }

    @Test
    public void quadKeepsItsPixelSizeOnSquarePixels() {
        float[] q = stamp(VideoStamp.BOTTOM_LEFT, 1f).quad(1920, 1080, 500, 60);
        assertEquals(500f, (q[4] - q[0]) / 2f * 1920, 0.01);
        assertEquals(60f, (q[9] - q[1]) / 2f * 1080, 0.01);
    }

    @Test
    public void narrowPixelsGetAWiderQuad() {
        // 720x480 shown at 4:3 has pixels 8/9 as wide as they are tall.
        float[] q = stamp(VideoStamp.BOTTOM_LEFT, 8f / 9f).quad(720, 480, 240, 30);
        assertEquals(270f, (q[4] - q[0]) / 2f * 720, 0.01);
        assertEquals(30f, (q[9] - q[1]) / 2f * 480, 0.01);
    }

    @Test
    public void oversizedBitmapShrinksToFitKeepingItsShape() {
        float[] q = stamp(VideoStamp.BOTTOM_LEFT, 1f).quad(320, 240, 600, 60);
        float w = (q[4] - q[0]) / 2f * 320;
        float h = (q[9] - q[1]) / 2f * 240;
        assertTrue(w <= 320 - 2 * 12f + 0.01);
        assertEquals(10f, w / h, 0.01);
    }

    @Test
    public void badPixelAspectFallsBackToSquare() {
        assertEquals(1f, stamp(VideoStamp.BOTTOM_LEFT, 0f).pixelAspect, 0);
        assertEquals(1f, stamp(VideoStamp.BOTTOM_LEFT, Float.NaN).pixelAspect, 0);
    }

    @Test
    public void paintedTextFitsInsideTheBitmap() {
        for (int height : new int[]{480, 1080, 2160}) {
            VideoStamp s = stamp(VideoStamp.BOTTOM_LEFT, 1f);
            Bitmap b = s.newBitmap(height);
            // All eights is the widest, tallest string the format can produce.
            s.paint(b, "8888-88-88 88:88:88");
            int[] box = inkBox(b);
            assertTrue("drew nothing at " + height, box[2] >= box[0]);
            assertTrue("clipped left/top at " + height, box[0] > 0 && box[1] > 0);
            assertTrue("clipped right/bottom at " + height,
                box[2] < b.getWidth() - 1 && box[3] < b.getHeight() - 1);
            assertTrue("text should fill most of the width", box[2] - box[0] > b.getWidth() * 0.8);
        }
    }

    @Test
    public void paintReplacesThePreviousText() {
        VideoStamp s = stamp(VideoStamp.BOTTOM_LEFT, 1f);
        Bitmap b = s.newBitmap(1080);
        s.paint(b, "8888-88-88 88:88:88");
        s.paint(b, "1");
        int[] box = inkBox(b);
        assertTrue(box[2] - box[0] < b.getWidth() / 8);
    }

    @Test
    public void textIsWhiteWithADarkEdge() {
        VideoStamp s = stamp(VideoStamp.BOTTOM_LEFT, 1f);
        Bitmap b = s.newBitmap(1080);
        s.paint(b, s.text(WHEN));
        boolean white = false;
        boolean black = false;
        for (int y = 0; y < b.getHeight(); y++) {
            for (int x = 0; x < b.getWidth(); x++) {
                int p = b.getPixel(x, y);
                if (p == 0xFFFFFFFF) white = true;
                if (p == 0xFF000000) black = true;
            }
        }
        assertTrue(white && black);
        assertEquals(0, b.getPixel(0, 0));
    }

    @Test
    public void speedConvertsAndRounds() {
        // 29.0576 m/s is 65 mph and 104.6 km/h.
        assertEquals(65, VideoStamp.displaySpeed(29.0576f, VideoStamp.SPEED_MPH));
        assertEquals(105, VideoStamp.displaySpeed(29.0576f, VideoStamp.SPEED_KMH));
        assertEquals(36, VideoStamp.displaySpeed(10f, VideoStamp.SPEED_KMH));
        assertEquals(22, VideoStamp.displaySpeed(10f, VideoStamp.SPEED_MPH));
    }

    @Test
    public void parkedJitterReadsAsZeroAndNonsenseAsNoReading() {
        assertEquals(0, VideoStamp.displaySpeed(0.3f, VideoStamp.SPEED_MPH));
        assertEquals(1, VideoStamp.displaySpeed(0.5f, VideoStamp.SPEED_MPH));
        assertEquals(-1, VideoStamp.displaySpeed(Float.NaN, VideoStamp.SPEED_MPH));
        assertEquals(-1, VideoStamp.displaySpeed(-1f, VideoStamp.SPEED_KMH));
        assertEquals(999, VideoStamp.displaySpeed(5000f, VideoStamp.SPEED_KMH));
    }

    @Test
    public void speedFollowsTheTimeInAFixedWidth() {
        float[] mps = {29.0576f};
        VideoStamp s = speedStamp(true, VideoStamp.SPEED_MPH, mps);
        assertEquals("2026-12-07 15:37:05   65 mph", s.text(WHEN));
        mps[0] = 2.2352f;
        assertEquals("2026-12-07 15:37:05    5 mph", s.text(WHEN));
        mps[0] = Float.NaN;
        assertEquals("2026-12-07 15:37:05   -- mph", s.text(WHEN));
    }

    @Test
    public void speedAloneWhenTheTimeIsOff() {
        float[] mps = {27.7778f};
        assertEquals("100 km/h", speedStamp(false, VideoStamp.SPEED_KMH, mps).text(WHEN));
    }

    @Test
    public void missingReaderShowsNoReading() {
        VideoStamp s = new VideoStamp(VideoStamp.BOTTOM_LEFT, 1f, CHICAGO, false, VideoStamp.SPEED_MPH, null);
        assertEquals(" -- mph", s.text(WHEN));
    }

    @Test
    public void textIsRebuiltOnlyWhenWhatItShowsChanges() {
        float[] mps = {10f};
        VideoStamp s = speedStamp(true, VideoStamp.SPEED_MPH, mps);
        assertEquals("2026-12-07 15:37:05   22 mph", s.textIfChanged(WHEN));
        assertNull(s.textIfChanged(WHEN + 400));
        mps[0] = 10.05f;
        assertNull("same whole mph", s.textIfChanged(WHEN + 500));
        mps[0] = 11f;
        assertEquals("2026-12-07 15:37:05   25 mph", s.textIfChanged(WHEN + 600));
        assertEquals("2026-12-07 15:37:06   25 mph", s.textIfChanged(WHEN + 1000));
        mps[0] = Float.NaN;
        assertEquals("2026-12-07 15:37:06   -- mph", s.textIfChanged(WHEN + 1100));
    }

    @Test
    public void speedOnlyTextIgnoresTheClock() {
        float[] mps = {10f};
        VideoStamp s = speedStamp(false, VideoStamp.SPEED_MPH, mps);
        assertEquals(" 22 mph", s.textIfChanged(WHEN));
        assertNull(s.textIfChanged(WHEN + 5000));
    }

    @Test
    public void bitmapIsWideEnoughForTimeAndSpeed() {
        float[] mps = {246.7f};
        VideoStamp s = speedStamp(true, VideoStamp.SPEED_KMH, mps);
        Bitmap b = s.newBitmap(1080);
        s.paint(b, "8888-88-88 88:88:88  888 km/h");
        int[] box = inkBox(b);
        assertTrue(box[0] > 0 && box[2] < b.getWidth() - 1);
        assertTrue(b.getWidth() > stamp(VideoStamp.BOTTOM_LEFT, 1f).newBitmap(1080).getWidth());
    }

    @Test
    public void staleFixIsNoReading() {
        assertEquals(12f, SpeedSource.reading(12f, 0), 0);
        assertEquals(12f, SpeedSource.reading(12f, SpeedSource.STALE_MS), 0);
        assertTrue(Float.isNaN(SpeedSource.reading(12f, SpeedSource.STALE_MS + 1)));
        assertTrue(Float.isNaN(SpeedSource.reading(Float.NaN, 100)));
    }

    /** left, top, right, bottom of the non-transparent pixels; right < left when there are none. */
    private static int[] inkBox(Bitmap b) {
        int[] box = {Integer.MAX_VALUE, Integer.MAX_VALUE, -1, -1};
        for (int y = 0; y < b.getHeight(); y++) {
            for (int x = 0; x < b.getWidth(); x++) {
                if ((b.getPixel(x, y) >>> 24) == 0) continue;
                box[0] = Math.min(box[0], x);
                box[1] = Math.min(box[1], y);
                box[2] = Math.max(box[2], x);
                box[3] = Math.max(box[3], y);
            }
        }
        return box;
    }
}
