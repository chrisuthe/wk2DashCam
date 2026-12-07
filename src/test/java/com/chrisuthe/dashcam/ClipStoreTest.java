package com.chrisuthe.dashcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Off-device tests for loop/locked clip storage and quota pruning. */
public class ClipStoreTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private File base;
    private File loopDir;
    private File lockedDir;

    @Before
    public void setUp() throws IOException {
        base = folder.newFolder("dvr");
        loopDir = new File(base, "loop");
        lockedDir = new File(base, "locked");
    }

    /** Creates a file on disk with content and an explicit lastModified timestamp. */
    private static File touch(File dir, String name, int len, long lastModified) throws IOException {
        dir.mkdirs();
        File f = new File(dir, name);
        Files.write(f.toPath(), new byte[len]);
        assertTrue("setLastModified failed", f.setLastModified(lastModified));
        return f;
    }

    // ------------------------------------------------------------------
    // newClip
    // ------------------------------------------------------------------

    @Test
    public void newClipGoesIntoLoopWithRoleAndTimestampName() {
        ClipStore store = new ClipStore(base, 1L << 30);
        File clip = store.newClip(CameraInfoModel.Role.REAR);
        assertTrue("loop dir should be created", loopDir.isDirectory());
        assertEquals(loopDir, clip.getParentFile());
        assertTrue("unexpected clip name: " + clip.getName(),
                clip.getName().matches("REAR_\\d{8}_\\d{6}\\.mp4"));
    }

    @Test
    public void newClipAppendsSuffixOnNameCollision() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File a = store.newClip(CameraInfoModel.Role.FRONT);
        // unique() can only see collisions on disk; the recorder creates the file
        // immediately after newClip, so simulate that before asking for the next one.
        touch(loopDir, a.getName(), 0, System.currentTimeMillis());
        File b = store.newClip(CameraInfoModel.Role.FRONT);
        assertFalse("colliding clip names must differ", a.getName().equals(b.getName()));
        assertEquals(a.getName().replace(".mp4", "_1.mp4"), b.getName());
    }

    // ------------------------------------------------------------------
    // finish / lock / discard
    // ------------------------------------------------------------------

    @Test
    public void finishUnlockedLeavesClipInLoop() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File clip = store.newClip(CameraInfoModel.Role.REAR);
        File onDisk = touch(loopDir, clip.getName(), 100, System.currentTimeMillis());
        assertEquals("unlocked finish returns the same file", onDisk, store.finish(onDisk, false));
        assertEquals(loopDir, onDisk.getParentFile());
        assertTrue(onDisk.exists());
        assertFalse("unlocked clips must not create locked/", lockedDir.exists());
    }

    @Test
    public void finishLockedMovesClipToLockedDir() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File clip = store.newClip(CameraInfoModel.Role.REAR);
        File onDisk = touch(loopDir, clip.getName(), 100, System.currentTimeMillis());
        File dest = store.finish(onDisk, true);
        assertEquals(lockedDir, dest.getParentFile());
        assertTrue(dest.exists());
        assertFalse("source must be moved, not copied", onDisk.exists());
    }

    @Test
    public void lockMovesExistingLoopClip() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File clip = touch(loopDir, "REAR_20250101_000000.mp4", 10, 1000);
        store.lock(clip);
        File moved = new File(lockedDir, "REAR_20250101_000000.mp4");
        assertTrue(moved.exists());
        assertFalse(clip.exists());
    }

    @Test
    public void lockIgnoresMissingOrForeignFiles() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File missing = new File(loopDir, "REAR_missing.mp4");
        store.lock(missing); // must not throw, must not create anything
        assertFalse(lockedDir.exists());

        File outside = touch(base, "outside.mp4", 10, 1000);
        store.lock(outside);
        assertTrue("file outside loop/ must stay put", outside.exists());
        assertFalse(lockedDir.exists());
    }

    @Test
    public void discardDeletesTheClip() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File clip = touch(loopDir, "REAR_x.mp4", 10, 1000);
        store.discard(clip);
        assertFalse(clip.exists());
    }

    // ------------------------------------------------------------------
    // prune
    // ------------------------------------------------------------------

    @Test
    public void pruneUnderQuotaDeletesNothing() throws IOException {
        ClipStore store = new ClipStore(base, 10L << 20);
        File a = touch(loopDir, "a.mp4", 100, 1000);
        File b = touch(loopDir, "b.mp4", 100, 2000);
        store.prune();
        assertTrue(a.exists());
        assertTrue(b.exists());
    }

    @Test
    public void pruneDeletesOldestFirstUntilUnderQuota() throws IOException {
        // 3 x 1 MiB clips, quota 1.5 MiB: oldest two must go, newest survives.
        ClipStore store = new ClipStore(base, (3L << 20) / 2);
        File oldest = touch(loopDir, "old.mp4", 1 << 20, 1000);
        File middle = touch(loopDir, "mid.mp4", 1 << 20, 2000);
        File newest = touch(loopDir, "new.mp4", 1 << 20, 3000);
        store.prune();
        assertFalse("oldest should be pruned", oldest.exists());
        assertFalse("middle should be pruned", middle.exists());
        assertTrue("newest should survive", newest.exists());
    }

    @Test
    public void pruneNeverDeletesActiveClips() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 20);
        // An active clip that is also the oldest file on disk.
        File activeClip = store.newClip(CameraInfoModel.Role.REAR);
        File active = touch(loopDir, activeClip.getName(), 1 << 20, 1000);
        File filler1 = touch(loopDir, "filler1.mp4", 1 << 20, 2000);
        File filler2 = touch(loopDir, "filler2.mp4", 1 << 20, 3000);
        store.prune();
        assertTrue("active clip must survive even when oldest", active.exists());
        assertFalse(filler1.exists());
        assertFalse(filler2.exists());
    }

    @Test
    public void pruneLeavesLockedClipsAlone() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 20);
        File locked = touch(lockedDir, "REAR_locked.mp4", 1 << 20, 1000);
        touch(loopDir, "loop1.mp4", 1 << 20, 2000);
        store.prune();
        assertTrue("locked clips are exempt from pruning", locked.exists());
        assertTrue(locked.getParentFile().isDirectory());
    }

    // ------------------------------------------------------------------
    // pruneToNewest
    // ------------------------------------------------------------------

    @Test
    public void pruneToNewestKeepsTheNewestClipsOfEachCamera() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File rearOld = touch(loopDir, "REAR_20260101_000000.mp4", 10, 1000);
        File rearMid = touch(loopDir, "REAR_20260101_000100.mp4", 10, 2000);
        File rearNew = touch(loopDir, "REAR_20260101_000200.mp4", 10, 3000);
        File frontOld = touch(loopDir, "FRONT_20260101_000000.mp4", 10, 1000);
        File frontNew = touch(loopDir, "FRONT_20260101_000100.mp4", 10, 2000);
        store.pruneToNewest(2);
        assertFalse(rearOld.exists());
        assertTrue(rearMid.exists());
        assertTrue(rearNew.exists());
        assertTrue("a camera under its limit loses nothing", frontOld.exists());
        assertTrue(frontNew.exists());
    }

    /** Footage from an earlier drive must survive however long the truck sat parked. */
    @Test
    public void pruneToNewestIgnoresHowOldTheClipsAre() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File ancient = touch(loopDir, "REAR_20200101_000000.mp4", 10, 1000);
        store.pruneToNewest(2);
        assertTrue(ancient.exists());
    }

    @Test
    public void pruneToNewestSparesActiveAndLockedClips() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        File activeClip = store.newClip(CameraInfoModel.Role.REAR);
        File active = touch(loopDir, activeClip.getName(), 10, 500);
        File locked = touch(lockedDir, "REAR_20260101_000000.mp4", 10, 600);
        File closedOld = touch(loopDir, "REAR_20260101_000100.mp4", 10, 1000);
        File closedNew = touch(loopDir, "REAR_20260101_000200.mp4", 10, 2000);
        store.pruneToNewest(1);
        assertTrue("the open clip does not count against the limit", active.exists());
        assertTrue(locked.exists());
        assertFalse(closedOld.exists());
        assertTrue(closedNew.exists());
    }

    @Test
    public void pruneToNewestWithNoLimitOrNoDirIsHarmless() throws IOException {
        ClipStore store = new ClipStore(base, 1L << 30);
        store.pruneToNewest(5); // no loop dir yet
        File clip = touch(loopDir, "REAR_20260101_000000.mp4", 10, 1000);
        store.pruneToNewest(0);
        assertTrue(clip.exists());
    }

    @Test
    public void pruneOnEmptyStoreIsHarmless() {
        ClipStore store = new ClipStore(base, 1L << 20);
        store.prune(); // no loop dir at all — must not throw
        assertTrue(!loopDir.exists() || loopDir.listFiles().length == 0);
    }
}