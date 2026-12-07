package com.chrisuthe.dashcam;

import android.os.Handler;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * One segment clock for every camera. TeslaCam tools group cameras by an identical
 * stamp, so the recorders rotate together at this clock's boundaries instead of each
 * on its own timeline. Encoder thread only.
 */
final class SegmentClock {
    // Cameras become ready a moment apart; the first segment waits this long so they all share it.
    static final long GATHER_MS = 2000;

    interface Timer {
        /** Calls boundary() once after delayMs, replacing any earlier schedule. */
        void schedule(long delayMs);

        void cancel();
    }

    interface Member {
        /** Asked at each boundary, so the member's next segment can start within a frame. */
        void requestKeyframe();
    }

    private final TeslaCamStore store;
    private final long segmentMs;
    private final Timer timer;
    private final LongSupplier wallClock;
    // Member -> the segment that was already running when it joined or failed, which it sits out.
    private final Map<Member, Long> sitsOut = new HashMap<>();
    private long id;
    private String stamp;

    SegmentClock(TeslaCamStore store, long segmentMs, Timer timer, LongSupplier wallClock) {
        this.store = store;
        this.segmentMs = segmentMs;
        this.timer = timer;
        this.wallClock = wallClock;
    }

    static SegmentClock onHandler(Handler enc, TeslaCamStore store, long segmentMs) {
        final SegmentClock[] self = new SegmentClock[1];
        final Runnable tick = () -> self[0].boundary();
        self[0] = new SegmentClock(store, segmentMs, new Timer() {
            @Override
            public void schedule(long delayMs) {
                enc.removeCallbacks(tick);
                enc.postDelayed(tick, delayMs);
            }

            @Override
            public void cancel() {
                enc.removeCallbacks(tick);
            }
        }, System::currentTimeMillis);
        return self[0];
    }

    void join(Member m) {
        if (sitsOut.isEmpty() && stamp == null) timer.schedule(GATHER_MS);
        sitsOut.put(m, stamp == null ? 0 : id);
    }

    void leave(Member m) {
        if (sitsOut.remove(m) == null || !sitsOut.isEmpty()) return;
        timer.cancel();
        stamp = null;
        store.endSegment();
    }

    void boundary() {
        if (sitsOut.isEmpty()) return;
        id++;
        stamp = store.beginSegment(wallClock.getAsLong());
        for (Member m : sitsOut.keySet()) m.requestKeyframe();
        timer.schedule(segmentMs);
    }

    /** The stamp m should be recording under now, or null while it waits for the next boundary. */
    String stampFor(Member m) {
        Long skip = sitsOut.get(m);
        if (stamp == null || skip == null || skip == id) return null;
        return stamp;
    }

    /** m lost its place in the running segment; a second file under the same stamp would not parse. */
    void sitOutRest(Member m) {
        if (sitsOut.containsKey(m)) sitsOut.put(m, id);
    }
}
