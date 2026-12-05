package com.chrisuthe.dashcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

final class DvrSettings {
    static final int SEGMENT = 0, CODEC = 1, STORAGE = 2, QUOTA = 3, AUTOSTART = 4;

    private static final int[] SEGMENT_MINUTES = {1, 3, 5};
    private static final int[] QUOTA_GB = {4, 8, 16, 32, 64, 128};

    final int segmentMinutes;
    final boolean hevc;
    final int storageIndex;
    final int quotaGb;
    final boolean autostart;

    private DvrSettings(SharedPreferences sp) {
        segmentMinutes = sp.getInt("dvr_segment_min", 1);
        hevc = sp.getBoolean("dvr_hevc", false);
        storageIndex = sp.getInt("dvr_storage_index", 0);
        quotaGb = sp.getInt("dvr_quota_gb", 16);
        autostart = sp.getBoolean("dvr_autostart", false);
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
            case SEGMENT: e.putInt("dvr_segment_min", next(SEGMENT_MINUTES, s.segmentMinutes)); break;
            case CODEC: e.putBoolean("dvr_hevc", !s.hevc); break;
            case STORAGE: e.putInt("dvr_storage_index", (s.storageIndex + 1) % storageRoots(ctx).size()); break;
            case QUOTA: e.putInt("dvr_quota_gb", next(QUOTA_GB, s.quotaGb)); break;
            case AUTOSTART: e.putBoolean("dvr_autostart", !s.autostart); break;
            default: break;
        }
        e.apply();
    }

    private static int next(int[] options, int current) {
        for (int i = 0; i < options.length; i++) {
            if (options[i] == current) return options[(i + 1) % options.length];
        }
        return options[0];
    }
}
