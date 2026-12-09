package com.chrisuthe.dashcam;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/** One camera's hardware encoder, cut into fixed-length fragmented MP4 segments at keyframes. */
final class SegmentRecorder implements SegmentClock.Member {
    private static final String TAG = "WK2Dashcam";
    // The hardware H.264 encoder's rated throughput stops at 1080p30; HEVC goes to 4K.
    private static final int MAX_AVC_PIXELS = 1920 * 1088;

    interface FailureListener {
        void onRecorderFailed(SegmentRecorder recorder);
    }

    private final CameraInfoModel.Role role;
    private final ClipStore store;
    private final TeslaCamStore tesla;
    private final SegmentClock clock;
    private final TeslaSei.Source driveData;
    private final Handler enc;
    private final FailureListener failureListener;
    private final long segmentUs;
    private final Size size;
    private final int sarNum;
    private final int sarDen;
    private final int fps;
    /** Closed clips this camera keeps in the loop. */
    private final int keepClips;
    private final MediaCodec codec;
    private Surface inputSurface;

    // Encoder-thread state.
    private boolean released;
    private MediaFormat trackFormat;
    private FragmentedMp4Writer writer;
    private File clipFile;
    private int samples;
    private long segStartUs;
    private long lastPtsUs;
    private boolean lockCurrent;
    private File lastClosed;
    // TeslaCam layout: the shared stamp the open segment was started under.
    private String stamp;

    /** displayAspect is the picture's real width over height, which for analog differs from the pixel grid. */
    SegmentRecorder(CameraInfoModel.Role role, Size size, float displayAspect, int fps, RecordingSession session,
                    Handler enc, FailureListener failureListener) throws IOException {
        DvrSettings settings = session.settings;
        this.role = role;
        this.store = session.store;
        this.tesla = session.tesla;
        this.clock = session.clock;
        this.driveData = session.driveData;
        this.enc = enc;
        this.failureListener = failureListener;
        this.segmentUs = settings.segmentMinutes * 60_000_000L;
        this.keepClips = DvrSettings.cycleClips(settings.segmentMinutes);
        this.size = size;
        int num = Math.round(displayAspect * size.getHeight());
        int den = size.getWidth();
        int g = java.math.BigInteger.valueOf(num).gcd(java.math.BigInteger.valueOf(den)).intValue();
        this.sarNum = num / g;
        this.sarDen = den / g;
        this.fps = fps;

        MediaCodec c;
        if (settings.hevc || size.getWidth() * size.getHeight() > MAX_AVC_PIXELS) {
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
        if (clock != null) enc.post(() -> {
            if (!released) clock.join(this);
        });
    }

    @Override
    public void requestKeyframe() {
        if (released) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(b);
        } catch (IllegalStateException e) {
            Log.w(TAG, role.label + " keyframe request failed", e);
        }
    }

    private MediaCodec create(String mime, Size size) throws IOException {
        boolean hevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime);
        long pixelsPerSec = (long) size.getWidth() * size.getHeight() * fps;
        int bitrate = (int) Math.max(1_500_000L, pixelsPerSec * (hevc ? 7 : 12) / 100);

        MediaFormat f = MediaFormat.createVideoFormat(mime, size.getWidth(), size.getHeight());
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        // 1s GOP so segments can rotate within a second of their target length.
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec c = MediaCodec.createEncoderByType(mime);
        try {
            c.setCallback(callback, enc);
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = c.createInputSurface();
            c.start();
            Log.i(TAG, role.label + " encoder " + c.getName() + " " + size + " " + fps + "fps @ " + bitrate / 1000 + "kbps");
            return c;
        } catch (RuntimeException e) {
            c.release();
            throw e;
        }
    }

    Surface getInputSurface() {
        return inputSurface;
    }

    /** Protects the in-progress segment and the one before it. Plain layout only. */
    void lockCurrent() {
        enc.post(() -> {
            if (released || store == null) return;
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
            if (clock != null) clock.leave(this);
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

        if (clock != null) {
            if (!followClock(pts, key)) return;
        } else {
            boolean rotate;
            if (writer == null) {
                rotate = true;
            } else if (pts <= lastPtsUs) {
                // Timestamps went backwards; start a clean segment rather than a broken timeline.
                rotate = true;
            } else {
                rotate = key && pts - segStartUs >= segmentUs;
            }
            if (rotate) {
                if (!key) return;
                closeSegment();
                if (!openSegment(pts, null)) return;
            }
        }

        try {
            lastPtsUs = pts;
            buf.position(info.offset).limit(info.offset + info.size);
            writer.writeSample(buf, pts - segStartUs, key, driveData != null ? driveData.nalForFrame() : null);
            samples++;
        } catch (IOException | RuntimeException e) {
            // Storage pulled or full; the next keyframe starts a fresh segment.
            Log.e(TAG, role.label + " segment write failed", e);
            closeSegment();
            if (clock != null) clock.sitOutRest(this);
        }
    }

    /**
     * TeslaCam layout: every camera rotates at the shared clock's boundary, on the keyframe
     * it requested there. Returns false if this frame has no segment to go into.
     */
    private boolean followClock(long pts, boolean key) {
        String want = clock.stampFor(this);
        if (writer != null && pts <= lastPtsUs) {
            // A second file under this stamp would not parse, so wait for the next boundary.
            closeSegment();
            clock.sitOutRest(this);
            return false;
        }
        if (want != null && want.equals(stamp)) return true;
        // Until the keyframe arrives, frames still belong to the segment that is ending.
        if (!key) return writer != null;
        closeSegment();
        if (want == null) return false;
        if (!openSegment(pts, want)) {
            clock.sitOutRest(this);
            return false;
        }
        return true;
    }

    private boolean openSegment(long pts, String teslaStamp) {
        if (trackFormat == null) return false;
        File f = tesla != null ? tesla.newRecording(teslaStamp, TeslaCamStore.camera(role)) : store.newClip(role);
        try {
            boolean hevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(trackFormat.getString(MediaFormat.KEY_MIME));
            writer = new FragmentedMp4Writer(f, hevc, size.getWidth(), size.getHeight(), sarNum, sarDen, codecConfig());
            clipFile = f;
            stamp = teslaStamp;
            samples = 0;
            segStartUs = pts;
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, role.label + " could not open segment " + f, e);
            if (tesla != null) tesla.finish(f, false);
            else store.discard(f);
            return false;
        }
    }

    /** csd-0 (and csd-1 for H.264) hold the parameter sets in Annex B form. */
    private byte[] codecConfig() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String key : new String[]{"csd-0", "csd-1"}) {
            ByteBuffer csd = trackFormat.getByteBuffer(key);
            if (csd == null) continue;
            byte[] bytes = new byte[csd.remaining()];
            csd.duplicate().get(bytes);
            out.write(bytes, 0, bytes.length);
        }
        return out.toByteArray();
    }

    private void closeSegment() {
        if (writer == null) return;
        boolean ok = samples > 0;
        try {
            writer.close();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, role.label + " segment close failed", e);
        }
        writer = null;
        File clip = clipFile;
        clipFile = null;
        stamp = null;
        if (tesla != null) {
            // Finalizing into TeslaCam/ and pruning happen on the store's own thread.
            tesla.finish(clip, ok);
            return;
        }
        if (ok) {
            lastClosed = store.finish(clip, lockCurrent);
            Log.i(TAG, role.label + " closed " + lastClosed.getName() + (lockCurrent ? " (locked)" : ""));
            lockCurrent = false;
        } else {
            store.discard(clip);
        }
        // Quota first, since that protects the disk; then cap how much footage is kept.
        store.prune();
        store.pruneToNewest(keepClips);
    }
}
