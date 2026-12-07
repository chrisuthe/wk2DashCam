package com.chrisuthe.dashcam;

/** What one press of record fixed: the settings and where clips go. Exactly one layout is set. */
final class RecordingSession {
    final DvrSettings settings;
    /** loop/ and locked/, or null in the TeslaCam layout. */
    final ClipStore store;
    /** The TeslaCam tree and its shared segment clock, or null in the plain layout. */
    final TeslaCamStore tesla;
    final SegmentClock clock;
    /** Road speed for the video overlay, or null when it is not shown. */
    final VideoStamp.SpeedReader speed;

    RecordingSession(DvrSettings settings, ClipStore store, VideoStamp.SpeedReader speed) {
        this.settings = settings;
        this.speed = speed;
        this.store = store;
        this.tesla = null;
        this.clock = null;
    }

    RecordingSession(DvrSettings settings, TeslaCamStore tesla, SegmentClock clock, VideoStamp.SpeedReader speed) {
        this.settings = settings;
        this.speed = speed;
        this.store = null;
        this.tesla = tesla;
        this.clock = clock;
    }
}
