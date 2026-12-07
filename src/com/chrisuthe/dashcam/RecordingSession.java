package com.chrisuthe.dashcam;

/** What one press of record fixed: the settings and where clips go. Exactly one layout is set. */
final class RecordingSession {
    final DvrSettings settings;
    /** loop/ and locked/, or null in the TeslaCam layout. */
    final ClipStore store;
    /** The TeslaCam tree and its shared segment clock, or null in the plain layout. */
    final TeslaCamStore tesla;
    final SegmentClock clock;

    RecordingSession(DvrSettings settings, ClipStore store) {
        this.settings = settings;
        this.store = store;
        this.tesla = null;
        this.clock = null;
    }

    RecordingSession(DvrSettings settings, TeslaCamStore tesla, SegmentClock clock) {
        this.settings = settings;
        this.store = null;
        this.tesla = tesla;
        this.clock = clock;
    }
}
