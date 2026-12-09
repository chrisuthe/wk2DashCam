package com.chrisuthe.dashcam;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Copies each camera frame to the encoder and to any attached previews. The camera only
 * ever sees one output surface, so adding or removing a consumer never touches its session.
 */
final class FrameTee implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "WK2Dashcam";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int RATE_SAMPLE_FRAMES = 15;
    // Signal probe: a small downsample of the picture, checked a couple of times a second.
    private static final int PROBE_SIZE = 16;
    private static final int PROBE_EVERY_FRAMES = 12;
    private static final int FLAT_RANGE = 30;
    private static final long STALL_MS = 1500;

    private static final String VERTEX_SHADER =
        "attribute vec4 aPos;\n"
        + "attribute vec4 aTex;\n"
        + "uniform mat4 uTexMatrix;\n"
        + "uniform mat2 uTurn;\n"
        + "varying vec2 vTex;\n"
        + "void main() {\n"
        + "  gl_Position = vec4(uTurn * aPos.xy, 0.0, 1.0);\n"
        + "  vTex = (uTexMatrix * aTex).xy;\n"
        + "}\n";
    private static final String FRAGMENT_SHADER =
        "#extension GL_OES_EGL_image_external : require\n"
        + "precision mediump float;\n"
        + "varying vec2 vTex;\n"
        + "uniform samplerExternalOES sTex;\n"
        + "void main() {\n"
        + "  gl_FragColor = texture2D(sTex, vTex);\n"
        + "}\n";
    // Triangle strip covering the whole target: x, y, u, v.
    private static final float[] QUAD = {
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f,
    };

    private final String name;
    private final Runnable onFirstFrame;
    private final IntConsumer onFrameRate;
    private final Consumer<Boolean> onSignal;
    private final ByteBuffer probe = ByteBuffer.allocateDirect(PROBE_SIZE * PROBE_SIZE * 4);
    private final Runnable stallCheck = this::checkStall;
    private final HandlerThread thread;
    private final Handler gl;
    private final FloatBuffer quad;
    private final float[] texMatrix = new float[16];
    // Turns the quad's corners, which still cover the target after any quarter turn.
    private final float[] turn = {1f, 0f, 0f, 1f};

    // GL-thread state.
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface idleSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface encoderEgl = EGL14.EGL_NO_SURFACE;
    private final Map<SurfaceTexture, Preview> previews = new LinkedHashMap<>();
    private Runnable onEncoderLost;
    // What to draw over the picture, or null. Each surface gets its own renderer, at its own size.
    private VideoStamp stampSpec;
    private final StampSlot encoderStamp = new StampSlot(false);
    private final int[] drawnSize = new int[2];

    /** One surface's stamp renderer, built on its first frame and rebuilt if the surface changes size. */
    private static final class StampSlot {
        /** A preview is seen on the screen's square pixels; a recording may be played back stretched. */
        final boolean onScreen;
        StampRenderer renderer;
        boolean failed;

        StampSlot(boolean onScreen) {
            this.onScreen = onScreen;
        }
    }

    private static final class Preview {
        final EGLSurface egl;
        /** Null for a preview that shows the bare picture. */
        final StampSlot stamp;

        Preview(EGLSurface egl, boolean stamped) {
            this.egl = egl;
            this.stamp = stamped ? new StampSlot(true) : null;
        }
    }
    private int program;
    private int aPos;
    private int aTex;
    private int uTexMatrix;
    private int uTurn;
    private int texId;
    private SurfaceTexture cameraTex;
    private boolean released;
    private int frames;
    private long firstFrameNanos;
    private long lastFrameMs;
    private int sinceProbe;
    private int flatProbes;
    private boolean signalLive = true;

    private volatile Surface cameraSurface;

    /**
     * All callbacks fire on the GL thread. onFirstFrame and onFrameRate fire once: when the
     * camera delivers a frame, and shortly after with the rate it is really running at.
     * onSignal fires whenever the picture goes away (frames stop, or turn into a flat
     * field as an unpowered analog camera gives) or comes back.
     */
    /** cropLeft is the fraction of the picture's width to cut from its left edge. */
    FrameTee(String name, Size size, float cropLeft, Runnable onFirstFrame, IntConsumer onFrameRate,
             Consumer<Boolean> onSignal) {
        this.name = name;
        this.onFirstFrame = onFirstFrame;
        this.onFrameRate = onFrameRate;
        this.onSignal = onSignal;
        quad = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        float[] q = QUAD.clone();
        q[2] = cropLeft;
        q[10] = cropLeft;
        quad.put(q).position(0);
        thread = new HandlerThread("WK2DashcamGl-" + name);
        thread.start();
        gl = new Handler(thread.getLooper());

        final CountDownLatch ready = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        gl.post(() -> {
            try {
                init(size);
            } catch (Throwable t) {
                failure[0] = t;
                teardown();
            }
            ready.countDown();
        });
        boolean done = false;
        try {
            done = ready.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        if (!done || failure[0] != null) {
            thread.quitSafely();
            throw new IllegalStateException("GL setup failed", failure[0]);
        }
        gl.postDelayed(stallCheck, 1000);
    }

    private void checkStall() {
        if (released) return;
        if (frames > 0 && SystemClock.uptimeMillis() - lastFrameMs > STALL_MS) setSignal(false, "frames stopped");
        gl.postDelayed(stallCheck, 1000);
    }

    private void setSignal(boolean live, String why) {
        if (signalLive == live) return;
        signalLive = live;
        Log.i(TAG, name + " video signal " + (live ? "back" : "lost: " + why));
        onSignal.accept(live);
    }

    /** A live picture always has detail in it; a dead input is one flat colour. */
    private void probeSignal() {
        draw(idleSurface);
        probe.clear();
        GLES20.glReadPixels(0, 0, PROBE_SIZE, PROBE_SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, probe);
        int min = Integer.MAX_VALUE;
        int max = 0;
        for (int i = 0; i < PROBE_SIZE * PROBE_SIZE * 4; i += 4) {
            int v = (probe.get(i) & 0xFF) + (probe.get(i + 1) & 0xFF) + (probe.get(i + 2) & 0xFF);
            if (v < min) min = v;
            if (v > max) max = v;
        }
        if (max - min > FLAT_RANGE) {
            flatProbes = 0;
            setSignal(true, null);
        } else if (++flatProbes >= 2) {
            setSignal(false, "flat picture, range " + (max - min));
        }
    }

    /** The single surface the camera session targets. */
    Surface getCameraSurface() {
        return cameraSurface;
    }

    /** onLost fires on the GL thread if the encoder surface stops accepting frames. */
    void setEncoder(Surface surface, Runnable onLost) {
        gl.post(() -> {
            if (released) return;
            destroyEncoder();
            encoderEgl = createWindowSurface(surface);
            if (encoderEgl == EGL14.EGL_NO_SURFACE) {
                onLost.run();
            } else {
                onEncoderLost = onLost;
            }
        });
    }

    /**
     * Turns the picture clockwise by 0, 90, 180 or 270 degrees on every surface. A quarter
     * turn swaps width and height, so the surfaces have to be shaped for it by the caller.
     */
    void setRotation(int degrees) {
        gl.post(() -> {
            int quarters = degrees / 90 & 3;
            float cos = quarters == 0 ? 1f : quarters == 2 ? -1f : 0f;
            float sin = quarters == 1 ? 1f : quarters == 3 ? -1f : 0f;
            // Column-major, and negated for clockwise: GL's y axis points up.
            turn[0] = cos;
            turn[1] = -sin;
            turn[2] = sin;
            turn[3] = cos;
        });
    }

    /** Text to draw over the recording and over the previews that asked for it; null for none. */
    void setStamp(VideoStamp spec) {
        gl.post(() -> {
            if (released) return;
            makeIdleCurrent();
            dropStamp(encoderStamp);
            for (Preview p : previews.values()) dropStamp(p.stamp);
            stampSpec = spec;
        });
    }

    /** Needs the context current. Also clears a past failure, so a new spec gets a fresh try. */
    private static void dropStamp(StampSlot slot) {
        if (slot == null) return;
        if (slot.renderer != null) slot.renderer.release();
        slot.renderer = null;
        slot.failed = false;
    }

    /**
     * Draws the stamp over the frame just drawn into the current surface. A failing stamp
     * must never cost footage, so it is dropped for that surface and the frame still goes out.
     */
    private void drawStamp(StampSlot slot) {
        if (stampSpec == null || slot == null || slot.failed) return;
        try {
            StampRenderer r = slot.renderer;
            if (r == null || r.surfaceW != drawnSize[0] || r.surfaceH != drawnSize[1]) {
                if (r != null) r.release();
                slot.renderer = null;
                if (drawnSize[0] <= 0 || drawnSize[1] <= 0) return;
                r = slot.renderer = new StampRenderer(stampSpec.copy(), drawnSize[0], drawnSize[1],
                    slot.onScreen ? 1f : stampSpec.recordedPixelAspect(drawnSize[0], drawnSize[1]));
            }
            r.draw(System.currentTimeMillis());
        } catch (RuntimeException e) {
            Log.w(TAG, name + " video overlay failed, carrying on without it", e);
            slot.renderer = null;
            slot.failed = true;
        }
    }

    /**
     * A still of the latest frame, width pixels wide at displayAspect, without the overlay.
     * done gets null when there is no picture yet; it runs on the GL thread.
     */
    void snapshot(int width, float displayAspect, Consumer<Bitmap> done) {
        if (!gl.post(() -> done.accept(grab(width, displayAspect)))) done.accept(null);
    }

    private Bitmap grab(int width, float displayAspect) {
        if (released || frames == 0 || !signalLive) return null;
        int height = Math.max(2, Math.round(width / displayAspect));
        EGLSurface still = EGL14.eglCreatePbufferSurface(display, config,
            new int[]{EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE}, 0);
        if (still == EGL14.EGL_NO_SURFACE) return null;
        try {
            draw(still);
            ByteBuffer px = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px);
            Bitmap upsideDown = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            upsideDown.copyPixelsFromBuffer(px);
            // GL reads rows from the bottom up.
            Matrix flip = new Matrix();
            flip.preScale(1f, -1f);
            Bitmap upright = Bitmap.createBitmap(upsideDown, 0, 0, width, height, flip, false);
            upsideDown.recycle();
            return upright;
        } catch (RuntimeException e) {
            Log.w(TAG, name + " snapshot failed", e);
            return null;
        } finally {
            makeIdleCurrent();
            EGL14.eglDestroySurface(display, still);
        }
    }

    /** after runs once no more frames will be drawn into the encoder surface. */
    void clearEncoder(Runnable after) {
        if (!gl.post(() -> {
            destroyEncoder();
            after.run();
        })) {
            after.run();
        }
    }

    /** stamped previews show the same overlay as the recording. */
    void addPreview(SurfaceTexture tex, boolean stamped) {
        gl.post(() -> {
            if (released || previews.containsKey(tex)) return;
            EGLSurface s = createWindowSurface(tex);
            if (s == EGL14.EGL_NO_SURFACE) return;
            previews.put(tex, new Preview(s, stamped));
            // Interval 0 makes swaps non-blocking, so a stalled view can't hold up the encoder.
            EGL14.eglMakeCurrent(display, s, s, context);
            EGL14.eglSwapInterval(display, 0);
        });
    }

    /** after runs once tex is no longer drawn into, so the caller may release it. */
    void removePreview(SurfaceTexture tex, Runnable after) {
        if (!gl.post(() -> {
            Preview p = previews.remove(tex);
            if (p != null) destroyPreview(p);
            if (after != null) after.run();
        })) {
            if (after != null) after.run();
        }
    }

    /** Blocks until the GL thread has let go of every surface. */
    void release() {
        gl.post(this::teardown);
        thread.quitSafely();
        try {
            thread.join(1500);
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if (released) return;
        try {
            if (EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) == EGL14.EGL_NO_SURFACE) makeIdleCurrent();
            cameraTex.updateTexImage();
            cameraTex.getTransformMatrix(texMatrix);
            lastFrameMs = SystemClock.uptimeMillis();
            if (++sinceProbe >= PROBE_EVERY_FRAMES) {
                sinceProbe = 0;
                probeSignal();
            }
            if (frames <= RATE_SAMPLE_FRAMES) {
                long now = SystemClock.elapsedRealtimeNanos();
                if (frames == 0) {
                    firstFrameNanos = now;
                    onFirstFrame.run();
                } else if (frames == RATE_SAMPLE_FRAMES) {
                    long fps = Math.round(RATE_SAMPLE_FRAMES * 1e9 / Math.max(1, now - firstFrameNanos));
                    onFrameRate.accept((int) Math.max(5, Math.min(60, fps)));
                }
                frames++;
            }
            if (encoderEgl != EGL14.EGL_NO_SURFACE) {
                draw(encoderEgl);
                drawStamp(encoderStamp);
                // Carry the sensor timestamp through so segment timing follows the camera clock.
                EGLExt.eglPresentationTimeANDROID(display, encoderEgl, cameraTex.getTimestamp());
                if (!EGL14.eglSwapBuffers(display, encoderEgl)) {
                    Log.w(TAG, name + " encoder surface lost, EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
                    Runnable lost = onEncoderLost;
                    destroyEncoder();
                    if (lost != null) lost.run();
                }
            }
            for (Iterator<Preview> it = previews.values().iterator(); it.hasNext(); ) {
                Preview p = it.next();
                draw(p.egl);
                drawStamp(p.stamp);
                if (!EGL14.eglSwapBuffers(display, p.egl)) {
                    Log.w(TAG, name + " preview surface lost, EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
                    it.remove();
                    destroyPreview(p);
                }
            }
        } catch (RuntimeException e) {
            Log.e(TAG, name + " frame tee failed", e);
        }
    }

    private void init(Size size) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw eglError("eglInitialize");

        int[] configAttrs = {
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw eglError("eglChooseConfig");
        }
        config = configs[0];

        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (context == EGL14.EGL_NO_CONTEXT) throw eglError("eglCreateContext");

        idleSurface = EGL14.eglCreatePbufferSurface(display, config,
            new int[]{EGL14.EGL_WIDTH, PROBE_SIZE, EGL14.EGL_HEIGHT, PROBE_SIZE, EGL14.EGL_NONE}, 0);
        if (idleSurface == EGL14.EGL_NO_SURFACE) throw eglError("eglCreatePbufferSurface");
        makeIdleCurrent();

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTurn = GLES20.glGetUniformLocation(program, "uTurn");

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        cameraTex = new SurfaceTexture(texId);
        cameraTex.setDefaultBufferSize(size.getWidth(), size.getHeight());
        cameraTex.setOnFrameAvailableListener(this, gl);
        cameraSurface = new Surface(cameraTex);
    }

    private void draw(EGLSurface target) {
        if (!EGL14.eglMakeCurrent(display, target, target, context)) throw eglError("eglMakeCurrent");
        int[] dim = drawnSize;
        EGL14.eglQuerySurface(display, target, EGL14.EGL_WIDTH, dim, 0);
        EGL14.eglQuerySurface(display, target, EGL14.EGL_HEIGHT, dim, 1);
        GLES20.glViewport(0, 0, dim[0], dim[1]);

        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        GLES20.glUniformMatrix2fv(uTurn, 1, false, turn, 0);
        quad.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aPos);
        quad.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private EGLSurface createWindowSurface(Object nativeWindow) {
        try {
            EGLSurface s = EGL14.eglCreateWindowSurface(display, config, nativeWindow,
                new int[]{EGL14.EGL_NONE}, 0);
            if (s == EGL14.EGL_NO_SURFACE) {
                Log.w(TAG, name + " eglCreateWindowSurface failed 0x" + Integer.toHexString(EGL14.eglGetError()));
            }
            return s;
        } catch (RuntimeException e) {
            Log.w(TAG, name + " eglCreateWindowSurface failed", e);
            return EGL14.EGL_NO_SURFACE;
        }
    }

    private void destroyEncoder() {
        onEncoderLost = null;
        if (encoderEgl == EGL14.EGL_NO_SURFACE) return;
        makeIdleCurrent();
        dropStamp(encoderStamp);
        EGL14.eglDestroySurface(display, encoderEgl);
        encoderEgl = EGL14.EGL_NO_SURFACE;
    }

    private void destroyPreview(Preview p) {
        makeIdleCurrent();
        dropStamp(p.stamp);
        EGL14.eglDestroySurface(display, p.egl);
    }

    private void makeIdleCurrent() {
        EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context);
    }

    private void teardown() {
        if (released) return;
        released = true;
        if (display == EGL14.EGL_NO_DISPLAY) return;
        if (cameraTex != null) cameraTex.setOnFrameAvailableListener(null);
        if (context != EGL14.EGL_NO_CONTEXT) {
            destroyEncoder();
            for (Preview p : previews.values()) destroyPreview(p);
            previews.clear();
            if (program != 0) GLES20.glDeleteProgram(program);
            if (texId != 0) GLES20.glDeleteTextures(1, new int[]{texId}, 0);
        }
        Surface s = cameraSurface;
        if (s != null) s.release();
        if (cameraTex != null) cameraTex.release();
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (idleSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idleSurface);
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
        // No eglTerminate: the display is shared with the other cameras' tees.
        EGL14.eglReleaseThread();
    }

    static int buildProgram(String vertexShader, String fragmentShader) {
        int vs = compile(GLES20.GL_VERTEX_SHADER, vertexShader);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentShader);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("link: " + GLES20.glGetProgramInfoLog(p));
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return p;
    }

    private static int compile(int type, String source) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private static IllegalStateException eglError(String what) {
        return new IllegalStateException(what + " failed 0x" + Integer.toHexString(EGL14.eglGetError()));
    }
}
