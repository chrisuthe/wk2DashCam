package com.chrisuthe.dashcam;

import android.graphics.Bitmap;
import android.opengl.GLES20;
import android.opengl.GLUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Draws a VideoStamp over the frame already in the current surface. Lives on one GL
 * thread and in one context; the caller sets the viewport to the whole surface first.
 */
final class StampRenderer {
    private static final String VERTEX_SHADER =
        "attribute vec4 aPos;\n"
        + "attribute vec2 aTex;\n"
        + "varying vec2 vTex;\n"
        + "void main() {\n"
        + "  gl_Position = aPos;\n"
        + "  vTex = aTex;\n"
        + "}\n";
    private static final String FRAGMENT_SHADER =
        "precision mediump float;\n"
        + "varying vec2 vTex;\n"
        + "uniform sampler2D sTex;\n"
        + "void main() {\n"
        + "  gl_FragColor = texture2D(sTex, vTex);\n"
        + "}\n";

    final int surfaceW;
    final int surfaceH;
    private final VideoStamp stamp;
    private final Bitmap bitmap;
    private final FloatBuffer quad;
    private final int program;
    private final int aPos;
    private final int aTex;
    private final int texId;

    /** pixelAspect is a surface pixel's width over its height as it will be seen. */
    StampRenderer(VideoStamp stamp, int surfaceW, int surfaceH, float pixelAspect) {
        this.stamp = stamp;
        this.surfaceW = surfaceW;
        this.surfaceH = surfaceH;
        bitmap = stamp.newBitmap(surfaceH);
        float[] q = stamp.quad(surfaceW, surfaceH, bitmap.getWidth(), bitmap.getHeight(), pixelAspect);
        quad = ByteBuffer.allocateDirect(q.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(q).position(0);

        program = FrameTee.buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
    }

    void draw(long wallMillis) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        String text = stamp.textIfChanged(wallMillis);
        if (text != null) {
            stamp.paint(bitmap, text);
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap);
        }
        GLES20.glUseProgram(program);
        quad.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aPos);
        quad.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aTex);
        // Android bitmaps are premultiplied.
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    /** Needs the context current. */
    void release() {
        GLES20.glDeleteTextures(1, new int[]{texId}, 0);
        GLES20.glDeleteProgram(program);
        bitmap.recycle();
    }
}
