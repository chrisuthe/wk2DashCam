package com.chrisuthe.dashcam;

import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clips on disk in the layout TeslaCam tools read:
 *
 *   TeslaCam/RecentClips/2026-12-07/2026-12-07_15-37-00-front.mp4
 *   TeslaCam/SavedClips/2026-12-07_15-41-12/{event.json, ...-front.mp4, ...}
 *
 * A segment records as fragmented MP4 in .dashcam-recording/, which survives a power
 * cut, and enters TeslaCam/ only as a finished standard MP4. Those tools scan every
 * file in the tree, so nothing partial may ever sit inside it.
 */
final class TeslaCamStore {
    private static final String TAG = "WK2Dashcam";
    static final String ROOT = "TeslaCam";
    static final String RECORDING_DIR = ".dashcam-recording";
    static final String REASON_MANUAL = "user_interaction_dashcam_icon_tapped";
    private static final long MIN_FREE_BYTES = 512L << 20;
    private static final String STAMP = "\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2}";
    static final Pattern CLIP_NAME = Pattern.compile(
        "(" + STAMP + ")-(front|back|left_repeater|right_repeater|left_pillar|right_pillar)\\.mp4");
    private static final String EVENT_SUFFIX = ".event";
    static final String THUMB = "thumb.png";

    /** A lock whose clips are not all finished yet. */
    private static final class Event {
        final File dir;
        final Set<String> stamps;
        final String json;

        Event(File dir, Set<String> stamps, String json) {
            this.dir = dir;
            this.stamps = stamps;
            this.json = json;
        }
    }

    private final File recordingDir;
    private final File recentDir;
    private final File savedDir;
    private final long quotaBytes;
    private final int keepSegments;
    private final Executor finalizer;

    private String current;
    private String previous;
    // Stamp -> recordings opened under it that are not finalized yet.
    private final Map<String, Integer> open = new HashMap<>();
    private final Set<File> recording = new HashSet<>();
    private final List<Event> pending = new ArrayList<>();

    TeslaCamStore(File base, long quotaBytes, int keepSegments) {
        // Rewriting a clip takes seconds, so it must stay off the encoder thread.
        this(base, quotaBytes, keepSegments,
            new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>()));
    }

    TeslaCamStore(File base, long quotaBytes, int keepSegments, Executor finalizer) {
        this.recordingDir = new File(base, RECORDING_DIR);
        this.recentDir = new File(base, ROOT + "/RecentClips");
        this.savedDir = new File(base, ROOT + "/SavedClips");
        this.quotaBytes = quotaBytes;
        this.keepSegments = keepSegments;
        this.finalizer = finalizer;
    }

    /** The side cameras take Tesla's fender-repeater names; cabin and hitch have no Tesla name. */
    static String camera(CameraInfoModel.Role role) {
        switch (role) {
            case FRONT: return "front";
            case REAR: return "back";
            case LEFT: return "left_repeater";
            default: return "right_repeater";
        }
    }

    /** Local time: tesla_dashcam reads the name that way. */
    static String stamp(long wallMs) {
        return new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date(wallMs));
    }

    static long stampMillis(String stamp) throws IOException {
        try {
            return new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).parse(stamp).getTime();
        } catch (ParseException e) {
            throw new IOException("bad clip stamp " + stamp);
        }
    }

    /**
     * Starts the segment every camera records next and returns its stamp. A stamp is
     * never reused, since the tools group cameras by it; a clash moves it on a second.
     */
    synchronized String beginSegment(long wallMs) {
        if (current != null) previous = current;
        long t = wallMs;
        String stamp = stamp(t);
        while (stamp.equals(previous) || exists(stamp)) {
            t += 1000;
            stamp = stamp(t);
        }
        current = stamp;
        completeEvents();
        return stamp;
    }

    /** No camera is recording any more, so the last segment is as complete as it will get. */
    synchronized void endSegment() {
        if (current != null) previous = current;
        current = null;
        completeEvents();
    }

    synchronized File newRecording(String stamp, String camera) {
        recordingDir.mkdirs();
        File f = new File(recordingDir, stamp + "-" + camera + ".mp4");
        open.merge(stamp, 1, Integer::sum);
        recording.add(f);
        return f;
    }

    /** The recorder has closed rec. ok is false for a file with nothing worth keeping. */
    void finish(File rec, boolean ok) {
        synchronized (this) {
            recording.remove(rec);
        }
        finalizer.execute(() -> {
            if (ok) finalizeRecording(rec);
            else rec.delete();
            synchronized (this) {
                Matcher m = CLIP_NAME.matcher(rec.getName());
                if (m.matches()) open.computeIfPresent(m.group(1), (k, n) -> n > 1 ? n - 1 : null);
                completeEvents();
            }
            prune();
        });
    }

    /**
     * Finishes what the last run left behind: recordings cut off by a power loss and
     * lock events that never completed. Queued ahead of this run's own clips.
     */
    void recover() {
        finalizer.execute(() -> {
            File[] files = recordingDir.listFiles();
            if (files == null) return;
            synchronized (this) {
                for (File f : files) {
                    if (f.getName().endsWith(EVENT_SUFFIX)) loadEvent(f);
                }
            }
            for (File f : files) {
                if (f.getName().endsWith(".tmp")) {
                    f.delete();
                    continue;
                }
                boolean live;
                synchronized (this) {
                    live = recording.contains(f);
                }
                if (!live && CLIP_NAME.matcher(f.getName()).matches()) finalizeRecording(f);
            }
            synchronized (this) {
                completeEvents();
            }
            prune();
        });
    }

    /**
     * Saves the previous and the current segment of every camera into one event folder
     * named by the moment of the lock. Returns that folder, or null when there is nothing to save.
     */
    synchronized File lockEvent(long wallMs, String reason, String cameraIndex, GpsFix place) {
        Set<String> stamps = new HashSet<>();
        if (previous != null) stamps.add(previous);
        if (current != null) stamps.add(current);
        for (Event e : pending) stamps.removeAll(e.stamps);
        if (stamps.isEmpty()) return null;

        long t = wallMs;
        File dir = new File(savedDir, stamp(t));
        while (dir.exists()) {
            t += 1000;
            dir = new File(savedDir, stamp(t));
        }
        if (!dir.mkdirs()) {
            Log.w(TAG, "Could not create " + dir);
            return null;
        }
        String json = eventJson(wallMs, reason, cameraIndex, place);
        Event event = new Event(dir, stamps, json);
        // Kept beside the recordings until the folder is complete, so a power cut can't lose the lock.
        try {
            recordingDir.mkdirs();
            Files.write(new File(recordingDir, dir.getName() + EVENT_SUFFIX).toPath(),
                (String.join(" ", stamps) + "\n" + json).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "Could not record lock event " + dir.getName(), e);
        }
        pending.add(event);
        moveIntoEvent(event);
        completeEvents();
        Log.i(TAG, "Locked " + stamps + " into " + dir.getName());
        return dir;
    }

    /**
     * Writes an event's thumb.png. It lands whole, through a temporary name, and only into a
     * folder that still exists, since the event may have been pruned meanwhile.
     */
    synchronized boolean writeThumb(File eventDir, byte[] png) {
        if (!eventDir.isDirectory()) return false;
        File tmp = new File(eventDir, THUMB + ".tmp");
        try {
            Files.write(tmp.toPath(), png);
            if (tmp.renameTo(new File(eventDir, THUMB))) return true;
        } catch (IOException e) {
            Log.w(TAG, "Could not write thumbnail for " + eventDir.getName(), e);
        }
        tmp.delete();
        return false;
    }

    /**
     * One flat object of strings, which is what the TeslaCam tools parse. Without a place
     * est_lat and est_lon are left out, since 0, 0 would read as a real one.
     */
    static String eventJson(long wallMs, String reason, String cameraIndex, GpsFix place) {
        String when = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date(wallMs));
        String where = place == null ? ""
            : String.format(Locale.US, "  \"est_lat\": \"%.4f\",\n  \"est_lon\": \"%.4f\",\n",
                place.latDeg, place.lonDeg);
        return "{\n  \"timestamp\": \"" + when + "\",\n  \"city\": \"\",\n" + where
            + "  \"reason\": \"" + reason + "\",\n  \"camera\": \"" + cameraIndex + "\"\n}\n";
    }

    /**
     * Deletes whole segments, every camera of one stamp, oldest first: until under the
     * quota and above the free-space floor, then down to keepSegments. Saved events are
     * never touched.
     */
    synchronized void prune() {
        TreeMap<String, List<File>> segments = new TreeMap<>();
        long total = 0;
        File[] days = recentDir.listFiles();
        if (days == null) return;
        for (File day : days) {
            File[] clips = day.listFiles();
            if (clips == null) continue;
            for (File f : clips) {
                Matcher m = CLIP_NAME.matcher(f.getName());
                if (!m.matches()) continue;
                total += f.length();
                segments.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(f);
            }
        }
        File[] inProgress = recordingDir.listFiles();
        if (inProgress != null) {
            for (File f : inProgress) total += f.length();
        }
        int count = segments.size();
        for (Map.Entry<String, List<File>> seg : segments.entrySet()) {
            boolean overQuota = total > quotaBytes || recentDir.getUsableSpace() < MIN_FREE_BYTES;
            boolean overCount = keepSegments > 0 && count > keepSegments;
            if (!overQuota && !overCount) break;
            String stamp = seg.getKey();
            // Cameras of this segment may still be on their way in.
            if (stamp.equals(current) || open.containsKey(stamp)) continue;
            for (File f : seg.getValue()) {
                long len = f.length();
                if (f.delete()) total -= len;
            }
            count--;
            Log.i(TAG, "Pruned segment " + stamp);
        }
        for (File day : days) {
            String[] left = day.list();
            if (left != null && left.length == 0) day.delete();
        }
    }

    private boolean exists(String stamp) {
        String prefix = stamp + "-";
        for (File dir : new File[]{recordingDir, new File(recentDir, stamp.substring(0, 10))}) {
            String[] names = dir.list();
            if (names == null) continue;
            for (String n : names) {
                if (n.startsWith(prefix)) return true;
            }
        }
        return false;
    }

    private void finalizeRecording(File rec) {
        Matcher m = CLIP_NAME.matcher(rec.getName());
        if (!m.matches()) return;
        String stamp = m.group(1);
        File tmp = new File(recordingDir, rec.getName() + ".tmp");
        try {
            // An earlier run may have finished this clip and died before removing the source.
            if (findFinished(rec.getName()) == null) {
                int frames = Mp4Finalizer.finalize(rec, tmp, stampMillis(stamp) / 1000);
                if (frames > 0) {
                    synchronized (this) {
                        File dir = destination(stamp);
                        dir.mkdirs();
                        File dest = new File(dir, rec.getName());
                        if (!tmp.renameTo(dest)) throw new IOException("could not move clip into " + dir);
                        Log.i(TAG, "Finished " + dest.getParentFile().getName() + "/" + dest.getName());
                    }
                }
            }
            rec.delete();
        } catch (IOException | RuntimeException e) {
            // The source stays, so the next start can try again.
            Log.e(TAG, "Could not finalize " + rec.getName(), e);
            tmp.delete();
        }
    }

    private File findFinished(String name) {
        File recent = new File(new File(recentDir, name.substring(0, 10)), name);
        if (recent.exists()) return recent;
        File[] events = savedDir.listFiles();
        if (events == null) return null;
        for (File e : events) {
            File f = new File(e, name);
            if (f.exists()) return f;
        }
        return null;
    }

    private File destination(String stamp) {
        for (Event e : pending) {
            if (e.stamps.contains(stamp)) return e.dir;
        }
        return new File(recentDir, stamp.substring(0, 10));
    }

    private void moveIntoEvent(Event event) {
        for (String stamp : event.stamps) {
            File[] clips = new File(recentDir, stamp.substring(0, 10)).listFiles();
            if (clips == null) continue;
            for (File f : clips) {
                if (f.getName().startsWith(stamp + "-") && !f.renameTo(new File(event.dir, f.getName()))) {
                    Log.w(TAG, "Could not lock " + f.getName());
                }
            }
        }
    }

    /** An event is complete once its segments have ended and all their clips are in the folder. */
    private void completeEvents() {
        for (Iterator<Event> it = pending.iterator(); it.hasNext(); ) {
            Event e = it.next();
            boolean waiting = false;
            for (String stamp : e.stamps) {
                if (stamp.equals(current) || open.containsKey(stamp)) waiting = true;
            }
            if (waiting) continue;
            it.remove();
            File marker = new File(recordingDir, e.dir.getName() + EVENT_SUFFIX);
            String[] clips = e.dir.list();
            if (clips == null || clips.length == 0) {
                e.dir.delete();
                marker.delete();
                continue;
            }
            // event.json goes in last and whole: its presence says the folder is complete.
            File tmp = new File(recordingDir, e.dir.getName() + ".json.tmp");
            try {
                Files.write(tmp.toPath(), e.json.getBytes(StandardCharsets.UTF_8));
                if (!tmp.renameTo(new File(e.dir, "event.json"))) throw new IOException("rename failed");
                marker.delete();
            } catch (IOException ex) {
                Log.w(TAG, "Could not write event.json for " + e.dir.getName(), ex);
                tmp.delete();
            }
        }
    }

    private void loadEvent(File marker) {
        String name = marker.getName().substring(0, marker.getName().length() - EVENT_SUFFIX.length());
        for (Event e : pending) {
            if (e.dir.getName().equals(name)) return;
        }
        try {
            String text = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8);
            int nl = text.indexOf('\n');
            if (nl < 0) throw new IOException("malformed");
            Set<String> stamps = new HashSet<>();
            for (String s : text.substring(0, nl).trim().split(" ")) {
                if (s.matches(STAMP)) stamps.add(s);
            }
            File dir = new File(savedDir, name);
            dir.mkdirs();
            Event event = new Event(dir, stamps, text.substring(nl + 1));
            pending.add(event);
            moveIntoEvent(event);
        } catch (IOException e) {
            Log.w(TAG, "Dropping unreadable lock event " + marker.getName());
            marker.delete();
        }
    }
}
