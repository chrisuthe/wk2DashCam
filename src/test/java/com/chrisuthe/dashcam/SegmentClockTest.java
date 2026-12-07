package com.chrisuthe.dashcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;

/** The shared clock is what gives every camera of a segment one stamp; the timer is driven by hand here. */
public class SegmentClockTest {
    private static final long SEGMENT_MS = 60_000;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static final class Cam implements SegmentClock.Member {
        int keyframeRequests;

        @Override
        public void requestKeyframe() {
            keyframeRequests++;
        }
    }

    private long now;
    /** Delay of the pending schedule, or -1 when nothing is scheduled. */
    private long scheduled = -1;
    private SegmentClock clock;

    @Before
    public void setUp() throws IOException {
        now = TeslaCamStore.stampMillis("2026-12-07_15-37-00");
        TeslaCamStore store = new TeslaCamStore(folder.newFolder("dvr"), 1L << 40, 0, Runnable::run);
        clock = new SegmentClock(store, SEGMENT_MS, new SegmentClock.Timer() {
            @Override
            public void schedule(long delayMs) {
                scheduled = delayMs;
            }

            @Override
            public void cancel() {
                scheduled = -1;
            }
        }, () -> now);
    }

    /** Lets the pending schedule elapse. */
    private void fire() {
        now += scheduled;
        scheduled = -1;
        clock.boundary();
    }

    @Test
    public void firstSegmentWaitsSoCamerasThatStartTogetherShareIt() {
        Cam front = new Cam();
        Cam back = new Cam();
        clock.join(front);
        assertEquals(SegmentClock.GATHER_MS, scheduled);
        assertNull("nothing to record under yet", clock.stampFor(front));
        clock.join(back);
        fire();
        assertEquals("2026-12-07_15-37-02", clock.stampFor(front));
        assertEquals(clock.stampFor(front), clock.stampFor(back));
        assertEquals(SEGMENT_MS, scheduled);
    }

    @Test
    public void everyCameraMovesToTheSameStampAtABoundary() {
        Cam front = new Cam();
        Cam back = new Cam();
        clock.join(front);
        clock.join(back);
        fire();
        String first = clock.stampFor(front);
        fire();
        assertNotEquals(first, clock.stampFor(front));
        assertEquals("2026-12-07_15-38-02", clock.stampFor(front));
        assertEquals(clock.stampFor(front), clock.stampFor(back));
    }

    @Test
    public void eachBoundaryAsksEveryCameraForAKeyframe() {
        Cam front = new Cam();
        Cam back = new Cam();
        clock.join(front);
        clock.join(back);
        fire();
        fire();
        assertEquals(2, front.keyframeRequests);
        assertEquals(2, back.keyframeRequests);
    }

    /** A hot-plugged camera must not open a short clip under a stamp of its own. */
    @Test
    public void cameraThatJoinsMidSegmentWaitsForTheNextBoundary() {
        Cam front = new Cam();
        Cam late = new Cam();
        clock.join(front);
        fire();
        clock.join(late);
        assertNull(clock.stampFor(late));
        assertEquals("2026-12-07_15-37-02", clock.stampFor(front));
        fire();
        assertEquals(clock.stampFor(front), clock.stampFor(late));
    }

    @Test
    public void cameraThatLostItsSegmentSitsOutTheRest() {
        Cam front = new Cam();
        Cam back = new Cam();
        clock.join(front);
        clock.join(back);
        fire();
        clock.sitOutRest(back);
        assertNull(clock.stampFor(back));
        assertEquals("2026-12-07_15-37-02", clock.stampFor(front));
        fire();
        assertEquals(clock.stampFor(front), clock.stampFor(back));
    }

    @Test
    public void clockStopsWithTheLastCameraAndStartsAfresh() {
        Cam front = new Cam();
        clock.join(front);
        fire();
        clock.leave(front);
        assertEquals(-1, scheduled);
        assertNull(clock.stampFor(front));

        now += 10 * SEGMENT_MS;
        clock.join(front);
        assertEquals(SegmentClock.GATHER_MS, scheduled);
        assertNull(clock.stampFor(front));
        fire();
        assertEquals("2026-12-07_15-47-04", clock.stampFor(front));
    }

    @Test
    public void strayTimerWithNoCamerasDoesNothing() {
        clock.boundary();
        assertEquals(-1, scheduled);
    }
}
