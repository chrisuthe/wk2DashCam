package com.chrisuthe.dashcam;

import android.util.Log;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Segment files on disk: loop/ is the FIFO ring, locked/ is exempt from pruning. */
final class ClipStore {
    private static final String TAG = "WK2Dashcam";
    private static final String PART = ".part";
    private static final long MIN_FREE_BYTES = 512L << 20;

    private final File loopDir;
    private final File lockedDir;
    private final long quotaBytes;
    private final Set<File> active = new HashSet<>();

    ClipStore(File base, long quotaBytes) {
        this.loopDir = new File(base, "loop");
        this.lockedDir = new File(base, "locked");
        this.quotaBytes = quotaBytes;
    }

    /** In-progress segments carry .part so a clip cut short by power loss is recognisable. */
    synchronized File newPartFile(CameraInfoModel.Role role) {
        loopDir.mkdirs();
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File f = unique(loopDir, role.name() + "_" + stamp, ".mp4" + PART);
        active.add(f);
        return f;
    }

    synchronized File finish(File part, boolean lock) {
        active.remove(part);
        String name = part.getName();
        String stem = name.substring(0, name.length() - (".mp4" + PART).length());
        File dir = lock ? lockedDir : loopDir;
        dir.mkdirs();
        File done = unique(dir, stem, ".mp4");
        if (!part.renameTo(done)) {
            Log.w(TAG, "Could not rename " + part + " -> " + done);
            return part;
        }
        return done;
    }

    synchronized void discard(File part) {
        active.remove(part);
        part.delete();
    }

    synchronized void lock(File clip) {
        if (!loopDir.equals(clip.getParentFile()) || !clip.exists()) return;
        lockedDir.mkdirs();
        File dest = unique(lockedDir, clip.getName().replace(".mp4", ""), ".mp4");
        if (!clip.renameTo(dest)) Log.w(TAG, "Could not lock " + clip);
    }

    /** Deletes oldest loop clips until under quota and above the free-space floor. */
    synchronized void prune() {
        File[] files = loopDir.listFiles();
        if (files == null) return;
        long total = 0;
        List<File> candidates = new ArrayList<>();
        for (File f : files) {
            total += f.length();
            if (!active.contains(f)) candidates.add(f);
        }
        candidates.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : candidates) {
            if (total <= quotaBytes && loopDir.getUsableSpace() >= MIN_FREE_BYTES) break;
            long len = f.length();
            if (f.delete()) {
                total -= len;
                Log.i(TAG, "Pruned " + f.getName());
            }
        }
    }

    private static File unique(File dir, String stem, String ext) {
        File f = new File(dir, stem + ext);
        for (int i = 1; f.exists(); i++) {
            f = new File(dir, stem + "_" + i + ext);
        }
        return f;
    }
}
