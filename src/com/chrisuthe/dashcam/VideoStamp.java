package com.chrisuthe.dashcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The text drawn over a camera's picture: what it says, how big it is and where it sits.
 * An instance remembers what it last showed, so each surface drawn to gets its own copy().
 */
final class VideoStamp {
    static final int BOTTOM_LEFT = 0, BOTTOM_RIGHT = 1, TOP_LEFT = 2, TOP_RIGHT = 3;
    static final String[] POSITION_NAMES = {"Bottom left", "Bottom right", "Top left", "Top right"};

    static final int SPEED_OFF = 0, SPEED_MPH = 1, SPEED_KMH = 2;
    static final String[] SPEED_NAMES = {"Off", "mph", "km/h"};

    /** Road speed in metres per second, or NaN when there is no current reading. */
    interface SpeedReader {
        float metersPerSecond();
    }

    private static final String PATTERN = "yyyy-MM-dd HH:mm:ss";
    private static final String GAP = "  ";
    private static final int MIN_TEXT_PX = 16;
    private static final int NO_READING = -1;
    // GPS wanders by a fraction of a metre per second while parked.
    private static final float STANDSTILL_MPS = 0.5f;

    final int position;
    /** The picture's real width over height, which for the analog cameras differs from the pixel grid. 0 if unknown. */
    final float displayAspect;

    private final SimpleDateFormat format = new SimpleDateFormat(PATTERN, Locale.US);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean showTime;
    private final int speedUnit;
    private final SpeedReader speed;
    private float baseline;
    private float inset;
    private long shownSecond = Long.MIN_VALUE;
    private int shownSpeed = Integer.MIN_VALUE;

    /** speedUnit is one of SPEED_*; speed may be null, which reads as no signal. */
    VideoStamp(int position, float displayAspect, TimeZone zone, boolean showTime, int speedUnit, SpeedReader speed) {
        this.position = position;
        this.displayAspect = displayAspect > 0 ? displayAspect : 0f;
        this.showTime = showTime;
        this.speedUnit = speedUnit == SPEED_MPH || speedUnit == SPEED_KMH ? speedUnit : SPEED_OFF;
        this.speed = speed;
        format.setTimeZone(zone);
        fill.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        fill.setColor(Color.WHITE);
        // A dark edge keeps the text readable over sky and headlights alike.
        outline.set(fill);
        outline.setColor(Color.BLACK);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeJoin(Paint.Join.ROUND);
    }

    VideoStamp copy() {
        return new VideoStamp(position, displayAspect, format.getTimeZone(), showTime, speedUnit, speed);
    }

    /**
     * A pixel's width over its height in a recording of this size: below 1 when the picture
     * is played back wider than its grid, as on the analog cameras.
     */
    float recordedPixelAspect(int surfaceW, int surfaceH) {
        if (displayAspect <= 0 || surfaceW <= 0 || surfaceH <= 0) return 1f;
        return displayAspect * surfaceH / surfaceW;
    }

    String text(long wallMillis) {
        return compose(showTime ? format.format(new Date(wallMillis)) : null, speedNow());
    }

    /** The text to show, or null while it is the same as the last one returned. Keeps the per-frame cost to a compare. */
    String textIfChanged(long wallMillis) {
        long second = showTime ? Math.floorDiv(wallMillis, 1000L) : 0;
        int now = speedNow();
        if (second == shownSecond && now == shownSpeed) return null;
        shownSecond = second;
        shownSpeed = now;
        return compose(showTime ? format.format(new Date(wallMillis)) : null, now);
    }

    /** Whole units as shown, or NO_READING. */
    private int speedNow() {
        if (speedUnit == SPEED_OFF) return NO_READING;
        return displaySpeed(speed != null ? speed.metersPerSecond() : Float.NaN, speedUnit);
    }

    static int displaySpeed(float mps, int unit) {
        if (Float.isNaN(mps) || mps < 0) return NO_READING;
        if (mps < STANDSTILL_MPS) return 0;
        float v = mps * (unit == SPEED_KMH ? 3.6f : 2.2369363f);
        return Math.min(999, Math.round(v));
    }

    private String compose(String time, int speedShown) {
        if (speedUnit == SPEED_OFF) return time != null ? time : "";
        // Right-aligned in a fixed width so the unit does not jump about as digits come and go.
        String s = (speedShown == NO_READING ? " --" : String.format(Locale.US, "%3d", speedShown))
            + " " + SPEED_NAMES[speedUnit];
        return time != null ? time + GAP + s : s;
    }

    /** The widest text this stamp can show; the font is monospaced, so only the length matters. */
    private String widest() {
        return compose(showTime ? PATTERN : null, 888);
    }

    /** Text height that stays legible from 480 lines up without crowding the picture. */
    static int textPx(int surfaceHeight) {
        return Math.max(MIN_TEXT_PX, Math.round(surfaceHeight * 0.04f));
    }

    /** A transparent bitmap sized for anything this stamp can show at this picture height. */
    Bitmap newBitmap(int surfaceHeight) {
        int px = textPx(surfaceHeight);
        fill.setTextSize(px);
        outline.setTextSize(px);
        outline.setStrokeWidth(Math.max(2f, px / 8f));
        inset = outline.getStrokeWidth();
        Paint.FontMetrics fm = fill.getFontMetrics();
        baseline = inset - fm.ascent;
        int width = (int) Math.ceil(fill.measureText(widest()) + 2 * inset);
        int height = (int) Math.ceil(fm.descent - fm.ascent + 2 * inset);
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }

    void paint(Bitmap into, String text) {
        into.eraseColor(Color.TRANSPARENT);
        Canvas c = new Canvas(into);
        c.drawText(text, inset, baseline, outline);
        c.drawText(text, inset, baseline, fill);
    }

    /**
     * Where the bitmap goes on the picture, as a triangle strip of x, y, u, v in GL clip
     * space. The bitmap is widened by the pixel aspect so the text is not squeezed on playback,
     * and shrunk to fit if the picture is too narrow for it.
     */
    float[] quad(int surfaceW, int surfaceH, int bitmapW, int bitmapH, float pixelAspect) {
        float margin = textPx(surfaceH) * 0.75f;
        float w = bitmapW / (pixelAspect > 0 ? pixelAspect : 1f);
        float h = bitmapH;
        float fit = Math.min(1f, Math.min((surfaceW - 2 * margin) / w, (surfaceH - 2 * margin) / h));
        w *= fit;
        h *= fit;
        boolean right = position == BOTTOM_RIGHT || position == TOP_RIGHT;
        boolean top = position == TOP_LEFT || position == TOP_RIGHT;
        float left = right ? surfaceW - margin - w : margin;
        float fromTop = top ? margin : surfaceH - margin - h;
        float x0 = left / surfaceW * 2f - 1f;
        float x1 = (left + w) / surfaceW * 2f - 1f;
        float yTop = 1f - fromTop / surfaceH * 2f;
        float yBottom = 1f - (fromTop + h) / surfaceH * 2f;
        return new float[]{
            x0, yBottom, 0f, 1f,
            x1, yBottom, 1f, 1f,
            x0, yTop, 0f, 0f,
            x1, yTop, 1f, 0f,
        };
    }
}
