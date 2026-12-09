package com.chrisuthe.dashcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

final class DvrSettings {
    static final int SEGMENT = 0, CODEC = 1, STORAGE = 2, QUOTA = 3, AUTOSTART = 4;
    static final int REVERSE = 5, REVERSE_LAYOUT = 6, REVERSE_HOLD = 7;
    static final int UPLOAD = 8, UPLOAD_NETWORK = 9, TESLACAM = 10;
    static final int STAMP_TIME = 11, STAMP_POSITION = 12, STAMP_SPEED = 13, DRIVE_DATA = 14;
    /** One per role, in the order of CameraInfoModel.Role. */
    static final int ROTATE_FRONT = 15, ROTATE_REAR = 16, ROTATE_LEFT = 17, ROTATE_RIGHT = 18;

    static final int UPLOAD_OFF = 0, UPLOAD_LOCKED = 1, UPLOAD_ALL = 2;
    static final String[] UPLOAD_NAMES = {"Off", "Locked clips", "All clips"};

    static final int[] SEGMENT_MINUTES = {1, 3, 5};

    /**
     * Footage retained per camera, in seconds, paired with each segment length.
     *
     * Clips are only ever complete files, so this is treated as a floor: the
     * effective window is rounded up to a whole number of segments by
     * effectiveCycleSeconds().
     */
    static final int[] CYCLE_SECONDS = {3 * 3600, 6 * 3600, 12 * 3600};
    private static final int[] QUOTA_GB = {4, 8, 16, 32, 64, 128};
    private static final int[] HOLD_SECONDS = {0, 3, 5};

    final int segmentMinutes;
    final boolean hevc;
    /** Record and upload in the folder layout and file format TeslaCam tools read. */
    final boolean teslaCam;
    /** Write GPS speed, position and heading into each H.264 frame, as Tesla does. */
    final boolean driveData;
    final int storageIndex;
    final int quotaGb;
    final boolean autostart;
    final boolean reverseOverlay;
    final int reverseLayout;
    final int reverseHoldSeconds;
    final int uploadMode;
    final boolean uploadAnyNetwork;
    final String uploadUrl;
    final String uploadToken;
    /** Burn the date and time into each recording. */
    final boolean stampTime;
    final int stampPosition;
    /** One of VideoStamp.SPEED_*: the unit of the speed burned in, or off. */
    final int stampSpeed;
    /** Degrees each role's picture is turned clockwise, indexed by the role's ordinal. */
    private final int[] rotation = new int[CameraInfoModel.Role.values().length];

    private DvrSettings(SharedPreferences sp) {
        segmentMinutes = sp.getInt("dvr_segment_min", 1);
        hevc = sp.getBoolean("dvr_hevc", false);
        teslaCam = sp.getBoolean("dvr_teslacam", false);
        driveData = sp.getBoolean("dvr_drive_data", false);
        storageIndex = sp.getInt("dvr_storage_index", 0);
        quotaGb = sp.getInt("dvr_quota_gb", 16);
        autostart = sp.getBoolean("dvr_autostart", false);
        reverseOverlay = sp.getBoolean("reverse_overlay", false);
        reverseLayout = sp.getInt("reverse_layout", ReverseOverlay.LAYOUT_REAR);
        reverseHoldSeconds = sp.getInt("reverse_hold_s", 3);
        int mode = sp.getInt("upload_mode", UPLOAD_OFF);
        uploadMode = mode >= 0 && mode < UPLOAD_NAMES.length ? mode : UPLOAD_OFF;
        uploadAnyNetwork = sp.getBoolean("upload_any_network", false);
        uploadUrl = sp.getString("upload_url", "");
        uploadToken = sp.getString("upload_token", "");
        stampTime = sp.getBoolean("stamp_time", false);
        int pos = sp.getInt("stamp_position", VideoStamp.BOTTOM_LEFT);
        stampPosition = pos >= 0 && pos < VideoStamp.POSITION_NAMES.length ? pos : VideoStamp.BOTTOM_LEFT;
        int unit = sp.getInt("stamp_speed", VideoStamp.SPEED_OFF);
        stampSpeed = unit >= 0 && unit < VideoStamp.SPEED_NAMES.length ? unit : VideoStamp.SPEED_OFF;
        for (CameraInfoModel.Role role : CameraInfoModel.Role.values()) {
            int degrees = sp.getInt(rotationKey(role), 0);
            rotation[role.ordinal()] = degrees == 90 || degrees == 180 || degrees == 270 ? degrees : 0;
        }
    }

    /** 0, 90, 180 or 270: how far the role's picture is turned clockwise. */
    int rotation(CameraInfoModel.Role role) {
        return rotation[role.ordinal()];
    }

    static final String ROTATION_KEY_PREFIX = "rotation_";

    private static String rotationKey(CameraInfoModel.Role role) {
        return ROTATION_KEY_PREFIX + role.name();
    }

    /** The role a ROTATE_* setting belongs to. */
    static CameraInfoModel.Role rotationRole(int which) {
        return CameraInfoModel.Role.values()[which - ROTATE_FRONT];
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(CameraInfoModel.PREFS, Context.MODE_PRIVATE);
    }

    static DvrSettings load(Context ctx) {
        return new DvrSettings(prefs(ctx));
    }

    /** App-specific dirs on every mounted volume: index 0 is internal, the rest are USB/SD. */
    static List<File> storageRoots(Context ctx) {
        List<File> roots = new ArrayList<>();
        for (File f : ctx.getExternalFilesDirs(null)) {
            if (f != null) roots.add(f);
        }
        if (roots.isEmpty()) roots.add(ctx.getFilesDir());
        return roots;
    }

    /** Falls back to internal when the chosen volume is not mounted. */
    File storageDir(Context ctx) {
        List<File> roots = storageRoots(ctx);
        File root = storageIndex < roots.size() ? roots.get(storageIndex) : roots.get(0);
        return new File(root, "dvr");
    }

    String storageLabel(Context ctx) {
        List<File> roots = storageRoots(ctx);
        if (storageIndex >= roots.size()) return "volume " + storageIndex + " missing (using internal)";
        File root = roots.get(storageIndex);
        boolean removable = false;
        try {
            removable = Environment.isExternalStorageRemovable(root);
        } catch (IllegalArgumentException ignored) {
        }
        long freeGb = root.getUsableSpace() >> 30;
        return (removable ? "USB/SD" : "Internal") + " · " + freeGb + " GB free";
    }

    /** Advances one setting to its next option. */
    static void cycle(Context ctx, int which) {
        DvrSettings s = load(ctx);
        SharedPreferences.Editor e = prefs(ctx).edit();
        switch (which) {
            // Both halves of the pairing move together so the retained window
            // stays a multiple of the segment length.
            case SEGMENT: {
                int i = indexOf(SEGMENT_MINUTES, s.segmentMinutes);
                int n = (i + 1) % SEGMENT_MINUTES.length;
                e.putInt("dvr_segment_min", SEGMENT_MINUTES[n]);
                e.putInt("dvr_cycle_s", CYCLE_SECONDS[n]);
                break;
            }
            case CODEC: e.putBoolean("dvr_hevc", !s.hevc); break;
            case TESLACAM: e.putBoolean("dvr_teslacam", !s.teslaCam); break;
            case DRIVE_DATA: e.putBoolean("dvr_drive_data", !s.driveData); break;
            case STORAGE: e.putInt("dvr_storage_index", (s.storageIndex + 1) % storageRoots(ctx).size()); break;
            case QUOTA: e.putInt("dvr_quota_gb", next(QUOTA_GB, s.quotaGb)); break;
            case AUTOSTART: e.putBoolean("dvr_autostart", !s.autostart); break;
            case REVERSE: e.putBoolean("reverse_overlay", !s.reverseOverlay); break;
            case REVERSE_LAYOUT:
                e.putInt("reverse_layout", (s.reverseLayout + 1) % ReverseOverlay.LAYOUT_NAMES.length);
                break;
            case REVERSE_HOLD: e.putInt("reverse_hold_s", next(HOLD_SECONDS, s.reverseHoldSeconds)); break;
            case UPLOAD: e.putInt("upload_mode", (s.uploadMode + 1) % UPLOAD_NAMES.length); break;
            case UPLOAD_NETWORK: e.putBoolean("upload_any_network", !s.uploadAnyNetwork); break;
            case STAMP_TIME: e.putBoolean("stamp_time", !s.stampTime); break;
            case STAMP_SPEED: e.putInt("stamp_speed", (s.stampSpeed + 1) % VideoStamp.SPEED_NAMES.length); break;
            case STAMP_POSITION:
                e.putInt("stamp_position", (s.stampPosition + 1) % VideoStamp.POSITION_NAMES.length);
                break;
            case ROTATE_FRONT:
            case ROTATE_REAR:
            case ROTATE_LEFT:
            case ROTATE_RIGHT: {
                CameraInfoModel.Role role = rotationRole(which);
                e.putInt(rotationKey(role), (s.rotation(role) + 90) % 360);
                break;
            }
            default: break;
        }
        e.apply();
    }

    static void setUploadUrl(Context ctx, String url) {
        prefs(ctx).edit().putString("upload_url", url.trim()).apply();
    }

    static void setUploadToken(Context ctx, String token) {
        prefs(ctx).edit().putString("upload_token", token.trim()).apply();
    }

    /** GPS is needed for the speed overlay and for drive data in clips. */
    boolean wantsGps() {
        return stampSpeed != VideoStamp.SPEED_OFF || driveData;
    }

    static int indexOf(int[] options, int current) {
        for (int i = 0; i < options.length; i++) {
            if (options[i] == current) return i;
        }
        return -1;
    }

    /** Seconds of footage to retain per camera for the given segment length. */
    static int cycleSeconds(int segmentMinutes) {
        int i = indexOf(SEGMENT_MINUTES, segmentMinutes);
        return i < 0 ? CYCLE_SECONDS[0] : CYCLE_SECONDS[i];
    }

    /**
     * Retention actually applied, in seconds: the requested window rounded up to
     * whole segments, so a retained clip is never a partial file.
     */
    static int effectiveCycleSeconds(int requestedSeconds, int segmentMinutes) {
        int segSecs = segmentMinutes * 60;
        if (segSecs <= 0 || requestedSeconds <= 0) return segSecs;
        int clips = (requestedSeconds + segSecs - 1) / segSecs;   // ceiling divide
        return clips * segSecs;
    }

    /** Whole clips each camera keeps in the loop for the given segment length. */
    static int cycleClips(int segmentMinutes) {
        int segSecs = segmentMinutes * 60;
        if (segSecs <= 0) return 0;
        return effectiveCycleSeconds(cycleSeconds(segmentMinutes), segmentMinutes) / segSecs;
    }

    private static int next(int[] options, int current) {
        for (int i = 0; i < options.length; i++) {
            if (options[i] == current) return options[(i + 1) % options.length];
        }
        return options[0];
    }
}
