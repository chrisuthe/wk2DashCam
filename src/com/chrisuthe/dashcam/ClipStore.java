package com.chrisuthe.dashcam;

import android.util.Log;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Segment files on disk: loop/ is the FIFO ring, locked/ is exempt from pruning. */
final class ClipStore {
    private static final String TAG = "WK2Dashcam";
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

    /** Clips are fragmented MP4, playable at any point, so they carry their final name from the start. */
    synchronized File newClip(CameraInfoModel.Role role) {
        loopDir.mkdirs();
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File f = unique(loopDir, role.name() + "_" + stamp, ".mp4");
        active.add(f);
        return f;
    }

    /** Marks a clip closed and prunable; a locked clip moves to locked/. */
    synchronized File finish(File clip, boolean lock) {
        active.remove(clip);
        if (!lock) return clip;
        lockedDir.mkdirs();
        File dest = unique(lockedDir, clip.getName().replace(".mp4", ""), ".mp4");
        if (!clip.renameTo(dest)) {
            Log.w(TAG, "Could not lock " + clip);
            return clip;
        }
        return dest;
    }

    synchronized boolean isActive(File clip) {
        return active.contains(clip);
    }

    synchronized void discard(File clip) {
        active.remove(clip);
        clip.delete();
    }

    synchronized void lock(File clip) {
        if (!loopDir.equals(clip.getParentFile()) || !clip.exists()) return;
        lockedDir.mkdirs();
        File dest = unique(lockedDir, clip.getName().replace(".mp4", ""), ".mp4");
        if (!clip.renameTo(dest)) Log.w(TAG, "Could not lock " + clip);
    }

    /**
     * Keeps each camera's newest keepPerCamera closed loop clips and deletes the rest.
     * Counting clips rather than wall-clock age means time spent parked or powered
     * off never expires footage. Always follows the quota prune, which is what
     * protects the disk; this only bounds how much footage is retained.
     */
    synchronized void pruneToNewest(int keepPerCamera) {
        File[] files = loopDir.listFiles();
        if (files == null || keepPerCamera <= 0) return;
        Map<String, List<File>> byCamera = new HashMap<>();
        for (File f : files) {
            if (active.contains(f)) continue;
            String name = f.getName();
            int cut = name.indexOf('_');
            byCamera.computeIfAbsent(cut < 0 ? name : name.substring(0, cut), k -> new ArrayList<>()).add(f);
        }
        for (List<File> clips : byCamera.values()) {
            clips.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : clips.subList(Math.min(keepPerCamera, clips.size()), clips.size())) {
                if (f.delete()) Log.i(TAG, "Expired " + f.getName());
            }
        }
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
