package com.chrisuthe.dashcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Off-device tests for the TeslaCam folder layout, lock events and recovery. Finalizing runs inline. */
public class TeslaCamStoreTest {
    private static final String[] CAMERAS = {"front", "back"};

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private File base;
    private long t0;

    @Before
    public void setUp() throws IOException {
        base = folder.newFolder("dvr");
        t0 = TeslaCamStore.stampMillis("2026-12-07_15-37-00");
    }

    private TeslaCamStore store(long quota, int keep) {
        return new TeslaCamStore(base, quota, keep, Runnable::run);
    }

    private TeslaCamStore store() {
        return store(1L << 40, 0);
    }

    /** Opens a recording for each camera under the segment starting at minute. */
    private List<File> open(TeslaCamStore store, int minute) throws IOException {
        String stamp = store.beginSegment(t0 + minute * 60_000L);
        List<File> files = new ArrayList<>();
        for (String cam : CAMERAS) {
            File f = store.newRecording(stamp, cam);
            TestMp4.writeRecording(f, 30, 30);
            files.add(f);
        }
        return files;
    }

    private void record(TeslaCamStore store, int minute) throws IOException {
        for (File f : open(store, minute)) store.finish(f, true);
    }

    /** Every file under the base, as sorted paths relative to it. */
    private List<String> tree() {
        List<String> out = new ArrayList<>();
        walk(base, "", out);
        Collections.sort(out);
        return out;
    }

    private static void walk(File dir, String prefix, List<String> out) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) walk(f, prefix + f.getName() + "/", out);
            else out.add(prefix + f.getName());
        }
    }

    @Test
    public void namesFollowTheTeslaCamConvention() {
        assertEquals("2026-12-07_15-37-00", TeslaCamStore.stamp(t0));
        assertEquals("front", TeslaCamStore.camera(CameraInfoModel.Role.FRONT));
        assertEquals("back", TeslaCamStore.camera(CameraInfoModel.Role.REAR));
        assertEquals("left_repeater", TeslaCamStore.camera(CameraInfoModel.Role.LEFT));
        assertEquals("right_repeater", TeslaCamStore.camera(CameraInfoModel.Role.RIGHT));
        assertTrue(TeslaCamStore.CLIP_NAME.matcher("2026-12-07_15-37-00-left_repeater.mp4").matches());
        assertFalse(TeslaCamStore.CLIP_NAME.matcher("2026-12-07_15-37-00-front_1.mp4").matches());
        assertFalse(TeslaCamStore.CLIP_NAME.matcher("2026-12-07_15-37-00-cabin.mp4").matches());
        assertFalse(TeslaCamStore.CLIP_NAME.matcher("FRONT_20261207_153700.mp4").matches());
    }

    @Test
    public void finishedClipsLandInTheDayFolderUnderOneStamp() throws IOException {
        record(store(), 0);
        assertEquals(Arrays.asList(
            "TeslaCam/RecentClips/2026-12-07/2026-12-07_15-37-00-back.mp4",
            "TeslaCam/RecentClips/2026-12-07/2026-12-07_15-37-00-front.mp4"), tree());
    }

    @Test
    public void finishedClipIsAStandardMp4() throws IOException {
        record(store(), 0);
        byte[] clip = Files.readAllBytes(
            new File(base, "TeslaCam/RecentClips/2026-12-07/2026-12-07_15-37-00-front.mp4").toPath());
        assertTrue(TestMp4.find(clip, "moov/mvex") == null && TestMp4.find(clip, "moof") == null);
        assertEquals(30, TestMp4.u32(clip, TestMp4.find(clip, "moov/trak/mdia/minf/stbl/stsz").bodyStart + 8));
    }

    /** Tools scan the whole tree, so an open recording must be invisible to them. */
    @Test
    public void openRecordingsStayOutsideTheTree() throws IOException {
        TeslaCamStore store = store();
        open(store, 0);
        for (String path : tree()) assertTrue(path, path.startsWith(".dashcam-recording/"));
    }

    @Test
    public void aStampIsNeverUsedTwice() throws IOException {
        TeslaCamStore store = store();
        record(store, 0);
        assertEquals("2026-12-07_15-37-01", store.beginSegment(t0));
        TeslaCamStore fresh = store();
        File open = fresh.newRecording(fresh.beginSegment(t0 + 60_000), "front");
        TestMp4.writeRecording(open, 30, 30);
        assertEquals("2026-12-07_15-38-01", store().beginSegment(t0 + 60_000));
    }

    @Test
    public void emptyRecordingLeavesNothingBehind() throws IOException {
        TeslaCamStore store = store();
        for (File f : open(store, 0)) store.finish(f, false);
        assertTrue(tree().toString(), tree().isEmpty());
    }

    @Test
    public void lockSavesPreviousAndCurrentSegmentOfEveryCamera() throws IOException {
        TeslaCamStore store = store();
        record(store, 0);
        record(store, 1);
        List<File> current = open(store, 2);
        assertNotNull(store.lockEvent(t0 + 150_000, TeslaCamStore.REASON_MANUAL, "0", null));

        String event = "TeslaCam/SavedClips/2026-12-07_15-39-30/";
        // The previous segment moves at once; the folder is not complete until the current one closes.
        assertTrue(tree().contains(event + "2026-12-07_15-38-00-front.mp4"));
        assertTrue(tree().contains(event + "2026-12-07_15-38-00-back.mp4"));
        assertFalse(tree().contains(event + "event.json"));

        for (File f : current) store.finish(f, true);
        assertFalse("still the current segment", tree().contains(event + "event.json"));
        store.beginSegment(t0 + 180_000);

        List<String> saved = new ArrayList<>();
        for (String p : tree()) if (p.startsWith(event)) saved.add(p.substring(event.length()));
        assertEquals(Arrays.asList(
            "2026-12-07_15-38-00-back.mp4", "2026-12-07_15-38-00-front.mp4",
            "2026-12-07_15-39-00-back.mp4", "2026-12-07_15-39-00-front.mp4", "event.json"), saved);
        assertTrue("the segment before the previous one stays recent",
            tree().contains("TeslaCam/RecentClips/2026-12-07/2026-12-07_15-37-00-front.mp4"));
    }

    @Test
    public void eventJsonIsOneFlatObjectOfStrings() throws IOException {
        TeslaCamStore store = store();
        record(store, 0);
        store.endSegment();
        store.lockEvent(t0 + 72_000, TeslaCamStore.REASON_MANUAL, "0", null);
        String json = new String(Files.readAllBytes(
            new File(base, "TeslaCam/SavedClips/2026-12-07_15-38-12/event.json").toPath()), StandardCharsets.UTF_8);
        assertTrue(json, json.contains("\"timestamp\": \"2026-12-07T15:38:12\""));
        assertTrue(json, json.contains("\"reason\": \"user_interaction_dashcam_icon_tapped\""));
        assertTrue(json, json.contains("\"camera\": \"0\""));
        assertTrue(json, json.contains("\"city\": \"\""));
        // No fix, so no coordinates at all rather than 0,0.
        assertFalse(json, json.contains("est_lat"));
    }

    @Test
    public void lockWithNothingRecordedDoesNothing() {
        assertNull(store().lockEvent(t0, TeslaCamStore.REASON_MANUAL, "0", null));
        assertTrue(tree().isEmpty());
    }

    @Test
    public void secondLockInTheSameSegmentAddsNoSecondEvent() throws IOException {
        TeslaCamStore store = store();
        record(store, 0);
        open(store, 1);
        assertNotNull(store.lockEvent(t0 + 70_000, TeslaCamStore.REASON_MANUAL, "0", null));
        assertNull(store.lockEvent(t0 + 80_000, TeslaCamStore.REASON_MANUAL, "0", null));
        assertEquals(1, new File(base, "TeslaCam/SavedClips").list().length);
    }

    @Test
    public void recordingCutOffByPowerLossIsFinishedOnTheNextStart() throws IOException {
        List<File> files = open(store(), 0);
        try (RandomAccessFile f = new RandomAccessFile(files.get(0), "rw")) {
            f.setLength(f.length() - 50);
        }
        TestMp4.writeRecording(files.get(1), 60, 30);
        try (RandomAccessFile f = new RandomAccessFile(files.get(1), "rw")) {
            f.setLength(f.length() - 50);
        }
        Files.write(new File(base, ".dashcam-recording/2026-12-07_15-37-00-back.mp4.tmp").toPath(), new byte[10]);

        store().recover();
        // front lost its only fragment; back keeps the whole one. Nothing is left in the recording folder.
        assertEquals(Collections.singletonList("TeslaCam/RecentClips/2026-12-07/2026-12-07_15-37-00-back.mp4"), tree());
    }

    @Test
    public void lockSurvivesAPowerCutBeforeItsClipsClosed() throws IOException {
        TeslaCamStore store = store();
        record(store, 0);
        open(store, 1);
        store.lockEvent(t0 + 70_000, TeslaCamStore.REASON_MANUAL, "0", null);

        store().recover();
        String event = "TeslaCam/SavedClips/2026-12-07_15-38-10/";
        List<String> saved = new ArrayList<>();
        for (String p : tree()) if (p.startsWith(event)) saved.add(p.substring(event.length()));
        assertEquals(Arrays.asList(
            "2026-12-07_15-37-00-back.mp4", "2026-12-07_15-37-00-front.mp4",
            "2026-12-07_15-38-00-back.mp4", "2026-12-07_15-38-00-front.mp4", "event.json"), saved);
        assertEquals(saved.size(), tree().size());
    }

    @Test
    public void recoveryDoesNotRedoAClipThatAlreadyMadeIt() throws IOException {
        TeslaCamStore store = store();
        record(store, 0);
        // The run died after moving the clip in but before removing the source.
        TestMp4.writeRecording(new File(base, ".dashcam-recording/2026-12-07_15-37-00-front.mp4"), 60, 30);
        File finished = new File(base, "TeslaCam/RecentClips/2026-12-07/2026-12-07_15-37-00-front.mp4");
        long before = finished.length();
        store().recover();
        assertEquals(before, finished.length());
        assertEquals(2, tree().size());
    }

    @Test
    public void quotaPrunesWholeSegmentsOldestFirstAndSparesEvents() throws IOException {
        TeslaCamStore big = store();
        record(big, 0);
        big.endSegment();
        big.lockEvent(t0 + 30_000, TeslaCamStore.REASON_MANUAL, "0", null);
        record(big, 1);
        record(big, 2);
        record(big, 3);
        long clip = new File(base, "TeslaCam/RecentClips/2026-12-07/2026-12-07_15-38-00-front.mp4").length();

        // Room for two segments of two cameras, not three.
        store(clip * 5, 0).prune();
        List<String> recent = new ArrayList<>();
        for (String p : tree()) if (p.contains("RecentClips")) recent.add(p.substring(p.lastIndexOf('/') + 1));
        assertEquals(Arrays.asList(
            "2026-12-07_15-39-00-back.mp4", "2026-12-07_15-39-00-front.mp4",
            "2026-12-07_15-40-00-back.mp4", "2026-12-07_15-40-00-front.mp4"), recent);
        assertTrue(new File(base, "TeslaCam/SavedClips/2026-12-07_15-37-30/2026-12-07_15-37-00-front.mp4").exists());
    }

    @Test
    public void retentionKeepsTheNewestSegments() throws IOException {
        TeslaCamStore store = store(1L << 40, 2);
        for (int minute = 0; minute < 4; minute++) record(store, minute);
        store.endSegment();
        store.prune();
        assertEquals(4, tree().size());
        assertTrue(tree().contains("TeslaCam/RecentClips/2026-12-07/2026-12-07_15-39-00-front.mp4"));
        assertTrue(tree().contains("TeslaCam/RecentClips/2026-12-07/2026-12-07_15-40-00-back.mp4"));
    }

    @Test
    public void emptyDayFoldersAreRemoved() throws IOException {
        TeslaCamStore store = store(1L << 40, 1);
        long nearMidnight = TeslaCamStore.stampMillis("2026-12-07_23-59-00") - t0;
        for (File f : open(store, (int) (nearMidnight / 60_000))) store.finish(f, true);
        for (File f : open(store, (int) (nearMidnight / 60_000) + 1)) store.finish(f, true);
        store.endSegment();
        store.prune();
        assertEquals(Collections.singletonList("2026-12-08"),
            Arrays.asList(new File(base, "TeslaCam/RecentClips").list()));
    }

    @Test
    public void eventJsonCarriesThePlaceWhenThereIsOne() {
        String json = TeslaCamStore.eventJson(t0, TeslaCamStore.REASON_MANUAL, "0",
            new GpsFix(44.977753, -93.265015, 0f, Float.NaN, 0));
        assertTrue(json, json.contains("\"est_lat\": \"44.9778\",\n  \"est_lon\": \"-93.2650\","));
        String none = TeslaCamStore.eventJson(t0, TeslaCamStore.REASON_MANUAL, "0", null);
        assertFalse(none, none.contains("est_"));
        assertTrue(none.contains("\"city\": \"\",\n  \"reason\""));
    }

    @Test
    public void thumbnailLandsInTheEventFolderWhole() throws IOException {
        TeslaCamStore store = store();
        record(store, 0);
        open(store, 1);
        File event = store.lockEvent(t0 + 70_000, TeslaCamStore.REASON_MANUAL, "0", null);
        assertNotNull(event);
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
        assertTrue(store.writeThumb(event, png));
        assertArrayEquals(png, Files.readAllBytes(new File(event, "thumb.png").toPath()));
        assertFalse(new File(event, "thumb.png.tmp").exists());
    }

    @Test
    public void thumbnailForAVanishedEventIsDropped() {
        File gone = new File(base, "TeslaCam/SavedClips/2026-12-07_15-41-12");
        assertFalse(store().writeThumb(gone, new byte[]{1}));
        assertFalse(gone.exists());
    }
}
