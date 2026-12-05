package com.chrisuthe.dashcam;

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
import java.util.function.IntConsumer;

/**
 * Copies each camera frame to the encoder and to any attached previews. The camera only
 * ever sees one output surface, so adding or removing a consumer never touches its session.
 */
final class FrameTee implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "WK2Dashcam";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int RATE_SAMPLE_FRAMES = 15;

    private static final String VERTEX_SHADER =
        "attribute vec4 aPos;\n"
        + "attribute vec4 aTex;\n"
        + "uniform mat4 uTexMatrix;\n"
        + "varying vec2 vTex;\n"
        + "void main() {\n"
        + "  gl_Position = aPos;\n"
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
    private final HandlerThread thread;
    private final Handler gl;
    private final FloatBuffer quad;
    private final float[] texMatrix = new float[16];

    // GL-thread state.
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface idleSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface encoderEgl = EGL14.EGL_NO_SURFACE;
    private final Map<SurfaceTexture, EGLSurface> previews = new LinkedHashMap<>();
    private Runnable onEncoderLost;
    private int program;
    private int aPos;
    private int aTex;
    private int uTexMatrix;
    private int texId;
    private SurfaceTexture cameraTex;
    private boolean released;
    private int frames;
    private long firstFrameNanos;

    private volatile Surface cameraSurface;

    /**
     * Both callbacks fire once, on the GL thread: onFirstFrame when the camera delivers a
     * frame, onFrameRate shortly after with the rate it is really running at.
     */
    FrameTee(String name, Size size, Runnable onFirstFrame, IntConsumer onFrameRate) {
        this.name = name;
        this.onFirstFrame = onFirstFrame;
        this.onFrameRate = onFrameRate;
        quad = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(QUAD).position(0);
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

    /** after runs once no more frames will be drawn into the encoder surface. */
    void clearEncoder(Runnable after) {
        if (!gl.post(() -> {
            destroyEncoder();
            after.run();
        })) {
            after.run();
        }
    }

    void addPreview(SurfaceTexture tex) {
        gl.post(() -> {
            if (released || previews.containsKey(tex)) return;
            EGLSurface s = createWindowSurface(tex);
            if (s == EGL14.EGL_NO_SURFACE) return;
            previews.put(tex, s);
            // Interval 0 makes swaps non-blocking, so a stalled view can't hold up the encoder.
            EGL14.eglMakeCurrent(display, s, s, context);
            EGL14.eglSwapInterval(display, 0);
        });
    }

    /** after runs once tex is no longer drawn into, so the caller may release it. */
    void removePreview(SurfaceTexture tex, Runnable after) {
        if (!gl.post(() -> {
            EGLSurface s = previews.remove(tex);
            if (s != null) destroySurface(s);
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
                // Carry the sensor timestamp through so segment timing follows the camera clock.
                EGLExt.eglPresentationTimeANDROID(display, encoderEgl, cameraTex.getTimestamp());
                if (!EGL14.eglSwapBuffers(display, encoderEgl)) {
                    Log.w(TAG, name + " encoder surface lost, EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
                    Runnable lost = onEncoderLost;
                    destroyEncoder();
                    if (lost != null) lost.run();
                }
            }
            for (Iterator<EGLSurface> it = previews.values().iterator(); it.hasNext(); ) {
                EGLSurface s = it.next();
                draw(s);
                if (!EGL14.eglSwapBuffers(display, s)) {
                    Log.w(TAG, name + " preview surface lost, EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
                    it.remove();
                    destroySurface(s);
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
            new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (idleSurface == EGL14.EGL_NO_SURFACE) throw eglError("eglCreatePbufferSurface");
        makeIdleCurrent();

        program = buildProgram();
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");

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
        int[] dim = new int[2];
        EGL14.eglQuerySurface(display, target, EGL14.EGL_WIDTH, dim, 0);
        EGL14.eglQuerySurface(display, target, EGL14.EGL_HEIGHT, dim, 1);
        GLES20.glViewport(0, 0, dim[0], dim[1]);

        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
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
        EGL14.eglDestroySurface(display, encoderEgl);
        encoderEgl = EGL14.EGL_NO_SURFACE;
    }

    private void destroySurface(EGLSurface s) {
        makeIdleCurrent();
        EGL14.eglDestroySurface(display, s);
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
            for (EGLSurface s : previews.values()) destroySurface(s);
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

    private static int buildProgram() {
        int vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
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
