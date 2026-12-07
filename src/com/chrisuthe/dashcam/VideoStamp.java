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
 * The text burned into a recording: what it says, how big it is and where it sits.
 * One instance belongs to one recorder and is used from that camera's GL thread.
 */
final class VideoStamp {
    static final int BOTTOM_LEFT = 0, BOTTOM_RIGHT = 1, TOP_LEFT = 2, TOP_RIGHT = 3;
    static final String[] POSITION_NAMES = {"Bottom left", "Bottom right", "Top left", "Top right"};

    private static final String PATTERN = "yyyy-MM-dd HH:mm:ss";
    private static final int MIN_TEXT_PX = 16;

    final int position;
    /** A pixel's width over its height; below 1 for the analog cameras, whose picture is shown wider than its grid. */
    final float pixelAspect;

    private final SimpleDateFormat format = new SimpleDateFormat(PATTERN, Locale.US);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float baseline;
    private float inset;

    VideoStamp(int position, float pixelAspect, TimeZone zone) {
        this.position = position;
        this.pixelAspect = pixelAspect > 0 ? pixelAspect : 1f;
        format.setTimeZone(zone);
        fill.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        fill.setColor(Color.WHITE);
        // A dark edge keeps the text readable over sky and headlights alike.
        outline.set(fill);
        outline.setColor(Color.BLACK);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeJoin(Paint.Join.ROUND);
    }

    String text(long wallMillis) {
        return format.format(new Date(wallMillis));
    }

    /** Text height that stays legible from 480 lines up without crowding the picture. */
    static int textPx(int surfaceHeight) {
        return Math.max(MIN_TEXT_PX, Math.round(surfaceHeight * 0.04f));
    }

    /** A transparent bitmap sized for any timestamp at this picture height. */
    Bitmap newBitmap(int surfaceHeight) {
        int px = textPx(surfaceHeight);
        fill.setTextSize(px);
        outline.setTextSize(px);
        outline.setStrokeWidth(Math.max(2f, px / 8f));
        inset = outline.getStrokeWidth();
        Paint.FontMetrics fm = fill.getFontMetrics();
        baseline = inset - fm.ascent;
        // The font is monospaced, so every timestamp is as wide as the pattern itself.
        int width = (int) Math.ceil(fill.measureText(PATTERN) + 2 * inset);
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
    float[] quad(int surfaceW, int surfaceH, int bitmapW, int bitmapH) {
        float margin = textPx(surfaceH) * 0.75f;
        float w = bitmapW / pixelAspect;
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
