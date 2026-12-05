package com.chrisuthe.dashcam;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Handler;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/** One camera's hardware encoder, cut into fixed-length MP4 segments at keyframes. */
final class SegmentRecorder {
    private static final String TAG = "WK2Dashcam";
    private static final int FPS = 30;

    interface FailureListener {
        void onRecorderFailed(SegmentRecorder recorder);
    }

    private final CameraInfoModel.Role role;
    private final ClipStore store;
    private final Handler enc;
    private final FailureListener failureListener;
    private final long segmentUs;
    private final MediaCodec codec;
    private Surface inputSurface;

    // Encoder-thread state.
    private boolean released;
    private MediaFormat trackFormat;
    private MediaMuxer muxer;
    private File partFile;
    private int track;
    private int samples;
    private long segStartUs;
    private long lastPtsUs;
    private boolean lockCurrent;
    private File lastClosed;

    SegmentRecorder(CameraInfoModel.Role role, Size size, DvrSettings settings, ClipStore store,
                    Handler enc, FailureListener failureListener) throws IOException {
        this.role = role;
        this.store = store;
        this.enc = enc;
        this.failureListener = failureListener;
        this.segmentUs = settings.segmentMinutes * 60_000_000L;

        MediaCodec c;
        if (settings.hevc) {
            try {
                c = create(MediaFormat.MIMETYPE_VIDEO_HEVC, size);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, role.label + " HEVC encoder unavailable, using H.264", e);
                c = create(MediaFormat.MIMETYPE_VIDEO_AVC, size);
            }
        } else {
            c = create(MediaFormat.MIMETYPE_VIDEO_AVC, size);
        }
        codec = c;
    }

    private MediaCodec create(String mime, Size size) throws IOException {
        boolean hevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime);
        long pixelsPerSec = (long) size.getWidth() * size.getHeight() * FPS;
        int bitrate = (int) Math.max(1_500_000L, pixelsPerSec * (hevc ? 7 : 12) / 100);

        MediaFormat f = MediaFormat.createVideoFormat(mime, size.getWidth(), size.getHeight());
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        // 1s GOP so segments can rotate within a second of their target length.
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec c = MediaCodec.createEncoderByType(mime);
        try {
            c.setCallback(callback, enc);
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = c.createInputSurface();
            c.start();
            Log.i(TAG, role.label + " encoder " + c.getName() + " " + size + " @ " + bitrate / 1000 + "kbps");
            return c;
        } catch (RuntimeException e) {
            c.release();
            throw e;
        }
    }

    Surface getInputSurface() {
        return inputSurface;
    }

    /** Protects the in-progress segment and the one before it. */
    void lockCurrent() {
        enc.post(() -> {
            if (released) return;
            lockCurrent = true;
            if (lastClosed != null) {
                store.lock(lastClosed);
                lastClosed = null;
            }
        });
    }

    /** Only call once the camera no longer targets the input surface. */
    void stop() {
        enc.post(() -> {
            if (released) return;
            released = true;
            closeSegment();
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
            }
            codec.release();
            inputSurface.release();
        });
    }

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override
        public void onInputBufferAvailable(MediaCodec c, int index) {
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo info) {
            if (released) return;
            try {
                ByteBuffer buf = c.getOutputBuffer(index);
                if (buf != null) handleSample(buf, info);
                c.releaseOutputBuffer(index, false);
            } catch (IllegalStateException e) {
                Log.w(TAG, role.label + " encoder output failed", e);
            }
        }

        @Override
        public void onOutputFormatChanged(MediaCodec c, MediaFormat format) {
            trackFormat = format;
        }

        @Override
        public void onError(MediaCodec c, MediaCodec.CodecException e) {
            Log.e(TAG, role.label + " encoder error", e);
            if (!released) failureListener.onRecorderFailed(SegmentRecorder.this);
        }
    };

    private void handleSample(ByteBuffer buf, MediaCodec.BufferInfo info) {
        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size == 0) return;
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        long pts = info.presentationTimeUs;

        boolean rotate;
        if (muxer == null) {
            rotate = true;
        } else if (pts <= lastPtsUs) {
            // Timestamps restarted (camera reopened); MediaMuxer needs them increasing.
            rotate = true;
        } else {
            rotate = key && pts - segStartUs >= segmentUs;
        }
        if (rotate) {
            if (!key) return;
            closeSegment();
            if (!openSegment(pts)) return;
        }

        try {
            lastPtsUs = pts;
            info.presentationTimeUs = pts - segStartUs;
            muxer.writeSampleData(track, buf, info);
            samples++;
        } catch (RuntimeException e) {
            // Storage pulled or full; the next keyframe starts a fresh segment.
            Log.e(TAG, role.label + " segment write failed", e);
            closeSegment();
        }
    }

    private boolean openSegment(long pts) {
        if (trackFormat == null) return false;
        File f = store.newPartFile(role);
        try {
            MediaMuxer m = new MediaMuxer(f.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                track = m.addTrack(trackFormat);
                m.start();
            } catch (RuntimeException e) {
                m.release();
                throw e;
            }
            muxer = m;
            partFile = f;
            samples = 0;
            segStartUs = pts;
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, role.label + " could not open segment " + f, e);
            store.discard(f);
            return false;
        }
    }

    private void closeSegment() {
        if (muxer == null) return;
        boolean ok = samples > 0;
        try {
            muxer.stop();
        } catch (RuntimeException e) {
            ok = false;
        }
        try {
            muxer.release();
        } catch (RuntimeException ignored) {
        }
        muxer = null;
        File part = partFile;
        partFile = null;
        if (ok) {
            lastClosed = store.finish(part, lockCurrent);
            Log.i(TAG, role.label + " closed " + lastClosed.getName() + (lockCurrent ? " (locked)" : ""));
            lockCurrent = false;
        } else {
            store.discard(part);
        }
        store.prune();
    }
}
